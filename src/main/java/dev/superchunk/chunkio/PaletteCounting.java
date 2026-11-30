package dev.superchunk.chunkio;

import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;

/** The counting behind {@code MixinPalettedContainerCount}, apart from the mixin so it can be tested. */
public final class PaletteCounting {

    /** Widest storage counted by array: 1,024 ids. The global palette is wider and goes to vanilla. */
    public static final int MAX_BITS = 10;

    private PaletteCounting() {
    }

    /**
     * How often each id occurs in packed storage, in the map vanilla's
     * {@code storage.getAll(id -> map.addTo(id, 1))} builds: the same keys inserted in the same order (each at its
     * first entry), so the same table and the same iteration order.
     */
    public static Int2IntOpenHashMap count(long[] raw, int bits, int size) {
        final int perLong = 64 / bits;
        final long mask = (1L << bits) - 1L;
        final int[] counts = new int[1 << bits];
        final int[] order = new int[1 << bits];
        int distinct = 0;
        int index = 0;
        for (long word : raw) {
            final int n = Math.min(perLong, size - index);
            if (n <= 0) {
                break;
            }
            index += n;
            if (word == 0L) {
                // a word of zeros is n entries of id 0
                if (counts[0] == 0) {
                    order[distinct++] = 0;
                }
                counts[0] += n;
                continue;
            }
            for (int k = 0; k < n; k++) {
                final int id = (int) (word & mask);
                word >>>= bits;
                if (counts[id]++ == 0) {
                    order[distinct++] = id;
                }
            }
        }
        final Int2IntOpenHashMap map = new Int2IntOpenHashMap();
        for (int i = 0; i < distinct; i++) {
            map.addTo(order[i], counts[order[i]]);
        }
        return map;
    }
}
