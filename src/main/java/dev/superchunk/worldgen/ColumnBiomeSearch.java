package dev.superchunk.worldgen;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * The nearest-biome search of {@link FlatClimateIndex} for targets that differ only in depth.
 *
 * <p><b>Why.</b> Biome fill asks for 1,536 biomes per chunk, and in the overworld five of the six
 * climate values are the same for all 96 of a quart column ({@link ClimateColumns}). The tree search
 * still weighed every node in all of them: 4.6% of worldgen worker CPU, 6.5% with the GPU on.
 *
 * <p><b>What.</b> A leaf's distance is a sum over the climate values, so for one column it is a
 * constant (everything but depth) plus the depth term, and the depth term depends only on the leaf's
 * depth range. Of all leaves with the same depth range, only the one with the least constant can be
 * nearest. The overworld's leaves (7,593 in 1.21.1) have four depth ranges, so a column is summed up by four
 * leaves, and a lookup in it adds four depth terms and takes the least.
 *
 * <p><b>Why identical, ties included.</b> Vanilla's search walks the tree depth first and moves to a
 * leaf only when it is strictly closer than the best so far, starting from the thread's last result.
 * A subtree it skips holds nothing strictly closer. So its answer is the last result if that is at
 * the least distance, and otherwise the first leaf in depth-first order that is. {@link #build}
 * keeps, per depth range, the first leaf in that order with the least constant; {@link #find} takes
 * the least total, on a tie the leaf first in that order, and lets the last result win a tie against
 * it. The caller stores the answer as the last result, as before.
 *
 * <p>Columns are found by their five values, so nothing is assumed about who asks or in which order.
 * One is summed up at its second lookup: where the climate changes with height, every target is new
 * and the tree search runs as it did. Kill switch
 * {@code -Dsuperchunk.worldgen.flatClimateSearch.columns=false}; the verify mode of
 * {@code MixinClimateParameterListFlat} covers this search too.
 */
final class ColumnBiomeSearch {

    static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.flatClimateSearch.columns", "true"));
    private static final boolean COUNT = Boolean.getBoolean("superchunk.worldgen.flatClimateSearch.verify");
    private static final LongAdder ANSWERED = new LongAdder();
    private static final LongAdder BUILT = new LongAdder();
    private static final LongAdder PASSED_ON = new LongAdder();

    /** Below this many nodes the tree search is as short as the lookup here (the Nether has six). */
    private static final int MIN_NODES = 64;
    /** A lookup adds one term per depth range. */
    private static final int MAX_RANGES = 16;

    private static final int STRIDE = FlatClimateIndex.STRIDE;
    /** 32 sets of two: a chunk has 16 columns, and two columns taking turns must not evict each other. */
    private static final int SET_BITS = 5;
    private static final int ENTRIES = 2 << SET_BITS;
    private static final int KEY = 5;

    private static final byte EMPTY = 0, SEEN = 1, SUMMED = 2;

    private final int[] bounds;
    private final int[] first;
    private final int[] count;
    /** Per leaf: its place in vanilla's depth-first order, and its depth range. */
    private final int[] order;
    private final int[] range;
    /** Per node: the depth ranges of the leaves under it, one bit each. */
    private final int[] ranges;
    private final int[] rangeMin;
    private final int[] rangeMax;
    private final ThreadLocal<Table> tables = new ThreadLocal<>();

    /** One thread's columns. Holds no reference to the search, so the thread does not keep the tree alive. */
    private static final class Table {
        final byte[] state = new byte[ENTRIES];
        final int[] keys = new int[ENTRIES * KEY];
        /** Per set, the way used last: the other one is replaced. */
        final byte[] recent = new byte[ENTRIES / 2];
        /** Per entry and depth range: the least constant and the first leaf that has it. */
        final long[] least;
        final int[] leaf;
        int lastBuilt = -1;

        Table(int rangeCount) {
            this.least = new long[ENTRIES * rangeCount];
            this.leaf = new int[ENTRIES * rangeCount];
        }
    }

    private ColumnBiomeSearch(int[] bounds, int[] first, int[] count, int[] order, int[] range, int[] ranges,
                              int[] rangeMin, int[] rangeMax) {
        this.bounds = bounds;
        this.first = first;
        this.count = count;
        this.order = order;
        this.range = range;
        this.ranges = ranges;
        this.rangeMin = rangeMin;
        this.rangeMax = rangeMax;
    }

    /** For a flattened tree ({@link FlatClimateIndex}'s arrays), or null where the tree search is as good. */
    static ColumnBiomeSearch of(int[] bounds, int[] first, int[] count) {
        int n = first.length;
        if (!ENABLED || n < MIN_NODES) {
            return null;
        }
        Map<Long, Integer> known = new LinkedHashMap<>();
        int[] range = new int[n];
        for (int i = 0; i < n; i++) {
            if (first[i] < 0) {
                long key = ((long) bounds[i * STRIDE + 8] << 32) | (bounds[i * STRIDE + 9] & 0xFFFFFFFFL);
                Integer r = known.get(key);
                if (r == null) {
                    if (known.size() == MAX_RANGES) {
                        return null;
                    }
                    r = known.size();
                    known.put(key, r);
                }
                range[i] = r;
            }
        }
        int[] rangeMin = new int[known.size()];
        int[] rangeMax = new int[known.size()];
        known.forEach((key, r) -> {
            rangeMin[r] = (int) (key >> 32);
            rangeMax[r] = (int) (long) key;
        });
        int[] order = new int[n];
        int[] ranges = new int[n];
        number(0, 0, first, count, order, range, ranges);
        return new ColumnBiomeSearch(bounds, first, count, order, range, ranges, rangeMin, rangeMax);
    }

    /** Numbers the leaves under {@code node} from {@code next} on, depth first; returns the next free number. */
    private static int number(int node, int next, int[] first, int[] count, int[] order, int[] range, int[] ranges) {
        if (first[node] < 0) {
            order[node] = next;
            ranges[node] = 1 << range[node];
            return next + 1;
        }
        int all = 0;
        for (int c = first[node], end = c + count[node]; c < end; c++) {
            next = number(c, next, first, count, order, range, ranges);
            all |= ranges[c];
        }
        ranges[node] = all;
        return next;
    }

    int depthRanges() {
        return this.rangeMin.length;
    }

    /**
     * The leaf vanilla's search ends at from {@code last} (the last result's node, or -1 for none), or
     * -1 at the first sight of a column: the caller then searches the tree. Every value is within
     * {@link FlatClimateIndex}'s exact range.
     */
    int find(int t0, int t1, int t2, int t3, int t4, int t5, int last) {
        Table table = this.tables.get();
        if (table == null) {
            table = new Table(this.rangeMin.length);
            this.tables.set(table);
        }
        int hash = ((((t0 * 31 + t1) * 31 + t2) * 31 + t3) * 31 + t5) * 0x9E3779B9;
        int set = hash >>> (32 - SET_BITS);
        int entry = set << 1 | table.recent[set];
        if (!holds(table, entry, t0, t1, t2, t3, t5)) {
            entry ^= 1;
            table.recent[set] = (byte) (entry & 1);
            if (!holds(table, entry, t0, t1, t2, t3, t5)) {
                int k = entry * KEY;
                int[] keys = table.keys;
                keys[k] = t0;
                keys[k + 1] = t1;
                keys[k + 2] = t2;
                keys[k + 3] = t3;
                keys[k + 4] = t5;
                table.state[entry] = SEEN;
                if (COUNT) {
                    PASSED_ON.increment();
                }
                return -1;
            }
        }
        final int n = this.rangeMin.length;
        final int at = entry * n;
        if (table.state[entry] != SUMMED) {
            sum(table, entry, at, t0, t1, t2, t3, t5);
        }
        final long[] least = table.least;
        final int[] leaf = table.leaf;
        long nearest = Long.MAX_VALUE;
        int best = -1;
        for (int r = 0; r < n; r++) {
            long d = least[at + r] + FlatClimateIndex.term(t4, this.rangeMin[r], this.rangeMax[r]);
            if (d < nearest || d == nearest && this.order[leaf[at + r]] < this.order[best]) {
                nearest = d;
                best = leaf[at + r];
            }
        }
        if (COUNT) {
            ANSWERED.increment();
        }
        if (last >= 0 && last != best) {
            int o = last * STRIDE;
            if (constant(last, Long.MAX_VALUE, t0, t1, t2, t3, t5)
                    + FlatClimateIndex.term(t4, this.bounds[o + 8], this.bounds[o + 9]) == nearest) {
                return last; // as near as the best: vanilla stays where it is
            }
        }
        return best;
    }

    private static boolean holds(Table table, int entry, int t0, int t1, int t2, int t3, int t5) {
        int k = entry * KEY;
        int[] keys = table.keys;
        return table.state[entry] != EMPTY && keys[k + 2] == t2 && keys[k + 3] == t3 && keys[k + 4] == t5
                && keys[k] == t0 && keys[k + 1] == t1;
    }

    private void sum(Table table, int entry, int at, int t0, int t1, int t2, int t3, int t5) {
        final int n = this.rangeMin.length;
        // Start just above what the column summed up before (usually the one next to it) would give here:
        // the walk then finds the first leaf at or below that, and prunes from its first node on.
        int near = table.lastBuilt;
        for (int r = 0; r < n; r++) {
            table.least[at + r] = near < 0 ? Long.MAX_VALUE
                    : constant(table.leaf[near * n + r], Long.MAX_VALUE, t0, t1, t2, t3, t5) + 1;
        }
        walk(0, table.least, table.leaf, at, t0, t1, t2, t3, t5);
        table.state[entry] = SUMMED;
        table.lastBuilt = entry;
        if (COUNT) {
            BUILT.increment();
        }
    }

    /** Depth first; a node is skipped when it holds nothing strictly closer for any depth range under it. */
    private void walk(int node, long[] least, int[] leaf, int at, int t0, int t1, int t2, int t3, int t5) {
        final int[] first = this.first;
        for (int c = first[node], end = c + this.count[node]; c < end; c++) {
            if (first[c] < 0) {
                int slot = at + this.range[c];
                long d = constant(c, least[slot], t0, t1, t2, t3, t5);
                if (d < least[slot]) {
                    least[slot] = d;
                    leaf[slot] = c;
                }
                continue;
            }
            long limit = 0L;
            for (int bits = this.ranges[c]; bits != 0; bits &= bits - 1) {
                limit = Math.max(limit, least[at + Integer.numberOfTrailingZeros(bits)]);
            }
            if (constant(c, limit, t0, t1, t2, t3, t5) < limit) {
                walk(c, least, leaf, at, t0, t1, t2, t3, t5);
            }
        }
    }

    /** {@code FlatClimateIndex.distance} without its depth term; a result {@code >= limit} may be a partial sum. */
    private long constant(int node, long limit, int t0, int t1, int t2, int t3, int t5) {
        final int[] b = this.bounds;
        int o = node * STRIDE;
        long s = FlatClimateIndex.term(t2, b[o + 4], b[o + 5]) + FlatClimateIndex.term(t3, b[o + 6], b[o + 7]);
        if (s >= limit) {
            return s;
        }
        s += FlatClimateIndex.term(t5, b[o + 10], b[o + 11]);
        if (s >= limit) {
            return s;
        }
        return s + FlatClimateIndex.term(t0, b[o], b[o + 1]) + FlatClimateIndex.term(t1, b[o + 2], b[o + 3])
                + FlatClimateIndex.term(0, b[o + 12], b[o + 13]);
    }

    /** Verify mode: how the lookups were answered. */
    static String counts() {
        return "columns: answered=" + ANSWERED.sum() + " summed up=" + BUILT.sum() + " left to the tree=" + PASSED_ON.sum();
    }
}
