package dev.superchunk.worldgen;

import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Remembers where the End's outer islands are, per chunk coordinate.
 *
 * <p><b>Why.</b> {@code DensityFunctions.EndIslandDensityFunction.getHeightValue} decides how high
 * the End's terrain can be at a point by looking at the 25 x 25 chunk coordinates around it and
 * asking, for each, whether an island is centred there: {@code islandNoise.getValue(cx, cz) < -0.9}.
 * That answer depends on the chunk coordinate and the seed only, yet it is computed again for
 * every one of those 625 neighbours, for each cell-corner column of every chunk and again for the
 * biome source: tens of thousands of simplex evaluations per chunk. A JFR profile of an End pregen
 * (2026-11-26) put 47% of all worldgen thread time in that one loop.
 *
 * <p><b>What.</b> The noise is evaluated once per chunk coordinate, a 32 x 32 page at a time, and
 * each page keeps only the coordinates that pass the test. {@link #height} is then the game's
 * {@code getHeightValue} with its 625-step loop replaced by a walk over the few islands of the (at
 * most four) pages its window touches ({@code MixinEndIslandCache}).
 *
 * <p><b>Why identical.</b> {@code SimplexNoise.getValue(double, double)} reads only its arguments
 * and the permutation table built in the constructor, so the test's answer for a coordinate never
 * changes. The height is a maximum over the islands in the window, each term computed here with the
 * game's own float expressions in the game's operand order, from the same integers. Vanilla takes
 * the maximum in row order and this takes it in page order: a maximum of finite floats does not
 * depend on the order ({@code Math.max} prefers +0.0 to -0.0 whichever comes first). Coordinates
 * the game's loop skips (within 64 of the origin) are skipped by the same test.
 *
 * <p>One cache per {@code SimplexNoise} instance, so each world seed has its own. Kill switch
 * {@code -Dsuperchunk.worldgen.endIslandCache=false}; verify mode
 * ({@code -Dsuperchunk.worldgen.endIslandCache.verify=true}) also runs the game's method for every
 * call and compares the float bits.
 */
public final class EndIslandCache {

    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.endIslandCache", "true"));
    public static final boolean VERIFY = Boolean.getBoolean("superchunk.worldgen.endIslandCache.verify");

    /** Implemented on {@code SimplexNoise}: its cache, made on first use. */
    public interface Holder {
        EndIslandCache superchunk$islandCache();

        void superchunk$setIslandCache(EndIslandCache cache);
    }

    private static final int SHIFT = 5;
    private static final int SIZE = 1 << SHIFT;
    /** Vanilla's {@code < -0.9F}: the float literal, widened for the comparison with a double. */
    private static final double THRESHOLD = (double) -0.9F;
    /** A page is a few dozen ints: 65,536 of them cover 67 million chunk coordinates. Past that, start over. */
    private static final int MAX_PAGES = 65_536;

    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-EndIslands");
    private static final AtomicLong VERIFIED = new AtomicLong();
    private static final AtomicLong MISMATCHES = new AtomicLong();

    /** Page key -> its islands, as (cx, cz) pairs. A page is built whole and never changed. */
    private final ConcurrentHashMap<Long, int[]> pages = new ConcurrentHashMap<>();
    /** Recently used pages by key hash: an entry is immutable and replaced whole. */
    private final Recent[] recent = new Recent[64];

    private record Recent(long key, int[] islands) {
    }

    /** The cache of {@code noise}. */
    public static EndIslandCache of(SimplexNoise noise) {
        Holder holder = (Holder) noise;
        EndIslandCache cache = holder.superchunk$islandCache();
        if (cache == null) {
            // A second thread may make another: both are correct and one is dropped.
            cache = new EndIslandCache();
            holder.superchunk$setIslandCache(cache);
        }
        return cache;
    }

    /** {@code EndIslandDensityFunction.getHeightValue(noise, x, z)}. */
    public float height(SimplexNoise noise, int x, int z) {
        int i = x / 2;
        int j = z / 2;
        int k = x % 2;
        int l = z % 2;
        float f = 100.0F - Mth.sqrt((float) (x * x + z * z)) * 8.0F;
        f = Mth.clamp(f, -100.0F, 80.0F);
        int minX = i - 12;
        int maxX = i + 12;
        int minZ = j - 12;
        int maxZ = j + 12;
        for (int px = minX >> SHIFT; px <= maxX >> SHIFT; px++) {
            for (int pz = minZ >> SHIFT; pz <= maxZ >> SHIFT; pz++) {
                int[] islands = this.page(noise, px, pz);
                for (int n = 0; n < islands.length; n += 2) {
                    int cx = islands[n];
                    int cz = islands[n + 1];
                    if (cx < minX || cx > maxX || cz < minZ || cz > maxZ) {
                        continue;
                    }
                    long k1 = cx;
                    long l1 = cz;
                    if (k1 * k1 + l1 * l1 > 4096L) {
                        int i1 = cx - i;
                        int j1 = cz - j;
                        float f1 = (Mth.abs((float) k1) * 3439.0F + Mth.abs((float) l1) * 147.0F) % 13.0F + 9.0F;
                        float f2 = (float) (k - i1 * 2);
                        float f3 = (float) (l - j1 * 2);
                        float f4 = 100.0F - Mth.sqrt(f2 * f2 + f3 * f3) * f1;
                        f4 = Mth.clamp(f4, -100.0F, 80.0F);
                        f = Math.max(f, f4);
                    }
                }
            }
        }
        return f;
    }

    private int[] page(SimplexNoise noise, int px, int pz) {
        long key = ((long) px << 32) | (pz & 0xFFFFFFFFL);
        int hash = (px * 31 + pz) & (this.recent.length - 1);
        Recent seen = this.recent[hash];
        if (seen != null && seen.key == key) {
            return seen.islands;
        }
        int[] islands = this.pages.get(key);
        if (islands == null) {
            if (this.pages.size() >= MAX_PAGES) {
                this.pages.clear();
            }
            int[] built = build(noise, px, pz);
            int[] raced = this.pages.putIfAbsent(key, built);
            islands = raced == null ? built : raced;
        }
        this.recent[hash] = new Recent(key, islands);
        return islands;
    }

    /** Every coordinate of the page whose noise passes vanilla's island test. */
    private static int[] build(SimplexNoise noise, int px, int pz) {
        int[] found = new int[64];
        int count = 0;
        int x0 = px << SHIFT;
        int z0 = pz << SHIFT;
        for (int cx = x0; cx < x0 + SIZE; cx++) {
            for (int cz = z0; cz < z0 + SIZE; cz++) {
                if (noise.getValue((double) (long) cx, (double) (long) cz) < THRESHOLD) {
                    if (count + 2 > found.length) {
                        found = java.util.Arrays.copyOf(found, found.length * 2);
                    }
                    found[count++] = cx;
                    found[count++] = cz;
                }
            }
        }
        return java.util.Arrays.copyOf(found, count);
    }

    /** Verify mode: one answer against the game's own. */
    public static void recordVerify(int x, int z, float ours, float vanilla) {
        long checked = VERIFIED.incrementAndGet();
        if (Float.floatToRawIntBits(ours) != Float.floatToRawIntBits(vanilla) && MISMATCHES.incrementAndGet() <= 10) {
            LOGGER.error("[end-islands] VERIFY MISMATCH at ({}, {}): ours={} vanilla={}", x, z, ours, vanilla);
        }
        if ((checked & ((1L << 22) - 1)) == 0) {
            LOGGER.info("[end-islands] verify: checked={} mismatches={}", checked, MISMATCHES.get());
        }
    }

    /** Verify-mode summary at shutdown; zero mismatches is the gate. */
    public static void reportVerify() {
        if (VERIFY) {
            long m = MISMATCHES.get();
            LOGGER.info("[end-islands] VERIFY: heights checked={} MISMATCHES={} -> {}",
                    VERIFIED.get(), m, m == 0 ? "PASS" : "FAIL");
        }
    }
}
