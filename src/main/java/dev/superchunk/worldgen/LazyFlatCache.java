package dev.superchunk.worldgen;

import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.LongAdder;

/**
 * Switches and counters of the flat cache that fills on first read
 * ({@code MixinChunkNoiseSamplerFlatCache}).
 *
 * <p><b>Why.</b> A {@code NoiseChunk} works out every {@code flat_cache} value for its 5x5 quart
 * columns in its constructor: 1.9% of worldgen worker CPU, 2.7% with the GPU on. Many are never
 * read: the biome lookups use 4x4 of the columns, the fill takes corner columns its neighbours have
 * done from them, and with the GPU on nearly nothing of the fill is left on the CPU.
 *
 * <p><b>Why identical.</b> A value depends on its column alone: vanilla computes it from a
 * {@code SinglePointContext} at y 0, never from the sampler's position, and so does the first read.
 *
 * <p>Kill switch {@code -Dsuperchunk.worldgen.lazyFlatCache=false}.
 * {@code -Dsuperchunk.worldgen.lazyFlatCache.verify=true} also does vanilla's fill, compares each
 * value with it at its first read, and logs how many were read at all.
 */
public final class LazyFlatCache {

    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.lazyFlatCache", "true"));
    public static final boolean VERIFY = ENABLED && Boolean.getBoolean("superchunk.worldgen.lazyFlatCache.verify");

    private static final LongAdder PUT_OFF = new LongAdder();
    private static final LongAdder FILLED = new LongAdder();
    private static final LongAdder WRONG = new LongAdder();

    private LazyFlatCache() {
    }

    /** Verify mode: a value vanilla computes in the constructor. */
    public static void putOff() {
        PUT_OFF.increment();
    }

    /** Verify mode: the first read of a value gave {@code value} where vanilla has {@code expected}. */
    public static void filled(double value, double expected, int blockX, int blockZ) {
        FILLED.increment();
        if (Double.doubleToRawLongBits(value) != Double.doubleToRawLongBits(expected)) {
            WRONG.increment();
            if (WRONG.sum() <= 20) {
                LoggerFactory.getLogger("SuperChunk-LazyFlatCache").error("[lazy-flat-cache] MISMATCH at {},{}: {} instead of {}",
                        blockX, blockZ, value, expected);
            }
        }
        long filled = FILLED.sum();
        if ((filled & 0xFFFFF) == 0) {
            LoggerFactory.getLogger("SuperChunk-LazyFlatCache").info("[lazy-flat-cache] {} of {} values read ({}%), {} wrong",
                    filled, PUT_OFF.sum(), String.format("%.1f", 100.0 * filled / Math.max(1, PUT_OFF.sum())), WRONG.sum());
        }
    }
}
