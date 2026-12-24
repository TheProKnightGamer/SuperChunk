package dev.superchunk.worldgen;

import com.google.common.collect.MapMaker;
import net.minecraft.core.QuartPos;
import net.minecraft.util.CubicSpline;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Biome fill computes each climate parameter once per quart column instead of once per quart cell,
 * for the parameters that do not depend on y — what Noisium's biome-fill mixin was after, without
 * changing a single biome.
 *
 * <p>{@code ChunkAccess.fillBiomesFromNoise} asks {@code Climate.Sampler.sample} for every quart cell
 * of the chunk, 1,536 of them in a 384-block world, and each sample computes all six climate density
 * functions. In vanilla's overworld only depth reads y: temperature and vegetation are
 * {@code shifted_noise} with {@code y_scale} 0, continents, erosion and ridges are
 * {@code flat_cache}d 2D noise. So five of the six are the same for all 96 cells of a column, and the
 * two uncached noises (temperature, vegetation) were most of the sampler's cost.
 *
 * <p>Which functions qualify is decided once per noise router from its vanilla density functions
 * ({@link #decide}; DFC calls it before compiling, then {@link #register}s the compiled router),
 * with the same conservative rules as the aquifer's {@code AquiferCellSharing}: any function type
 * this class does not know, a mod's own types included, counts as reading y. Only the samplers
 * {@code NoiseChunk.cachedClimateSampler} makes for biome fill are tagged, and only while
 * {@code fillBiomesFromNoise} runs on this thread ({@link #arm}). The lookups themselves still happen
 * one per cell in vanilla's order, so the R-tree's warm start (which breaks exact ties) and every
 * biome are unchanged; each returned target is the one vanilla computes, value for value.
 *
 * <p>Stands down when another mod hooks {@code Climate.Sampler.sample} or
 * {@code NoiseChunk.cachedClimateSampler}. Kill switch {@code -Dsuperchunk.worldgen.climateColumns=false};
 * verify mode ({@code -Dsuperchunk.worldgen.climateColumns.verify=true}) also computes every target the
 * vanilla way and counts differences.
 *
 * <p>A level sampler's depth can also be hoisted into a per-column {@link DepthHoistedPlan}
 * (its 2D subtrees computed once per column, a small Y-only tree per quart-Y), behind
 * {@code -Dsuperchunk.worldgen.climateColumns.depthPlan} (off by default; the
 * {@link DepthSplit} stays the default for the linear shape). Verify mode counts plan
 * evaluations and mismatches separately ({@link #reportVerify}).
 */
public final class ClimateColumns {

    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.climateColumns", "true"));
    public static final boolean VERIFY = Boolean.getBoolean("superchunk.worldgen.climateColumns.verify");
    public static final boolean DEPTH_SPLIT =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.climateColumns.depthSplit", "true"));

    /**
     * Kill switch for the hoisted depth plan ({@code -Dsuperchunk.worldgen.climateColumns.depthPlan});
     * OFF by default: the plan path is new and unvalidated in-game, and the {@link DepthSplit}
     * (on by default) already covers the linear depth shape. Enable explicitly with {@code =true}.
     */
    public static final boolean DEPTH_PLAN =
            Boolean.getBoolean("superchunk.worldgen.climateColumns.depthPlan");

    /** Mask bits, in {@code Climate.Sampler} order. */
    public static final int TEMPERATURE = 1, HUMIDITY = 2, CONTINENTALNESS = 4, EROSION = 8, DEPTH = 16, WEIRDNESS = 32;

    /** Implemented on {@code Climate.Sampler}: which of its functions are reused per column (0 = none). */
    public interface Tagged {
        byte superchunk$columnMask();

        void superchunk$setColumnMask(byte mask);

        /** Marks a level's own sampler, built from {@code router}: values reused anywhere ({@link #sampleAnywhere}). */
        void superchunk$setLevelRouter(NoiseRouter router);

        /** A level sampler's depth as gradient + column offset ({@link #splitDepth}), or null. */
        DepthSplit superchunk$depthSplit();

        void superchunk$setDepthSplit(DepthSplit split);

        /** A level sampler's depth hoisted into a per-column plan ({@link DepthHoistedPlan}), or null. */
        DepthHoistedPlan superchunk$depthPlan();

        void superchunk$setDepthPlan(DepthHoistedPlan plan);
    }

    /**
     * A depth function of the form {@code y_clamped_gradient + offset} with a y-independent
     * offset: vanilla's overworld depth. {@code Ap2}'s ADD is {@code argument1 + argument2}, and a
     * double sum does not depend on operand order, so {@code gradient(y) + offset(x, z)} is the
     * function's value bit for bit, with the offset computed once per column.
     */
    public static final class DepthSplit {
        final DensityFunctions.YClampedGradient gradient;
        final DensityFunction offset;

        DepthSplit(DensityFunctions.YClampedGradient gradient, DensityFunction offset) {
            this.gradient = gradient;
            this.offset = offset;
        }
    }

    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-ClimateColumns");
    // Weak keys compare by identity: one entry per live router, compiled or vanilla.
    private static final Map<NoiseRouter, Byte> MASKS = new MapMaker().weakKeys().makeMap();
    private static final ThreadLocal<Columns> ARMED = ThreadLocal.withInitial(Columns::new);
    private static final ThreadLocal<Last> LAST = ThreadLocal.withInitial(Last::new);
    private static final AtomicBoolean LOGGED = new AtomicBoolean();
    private static final AtomicBoolean SPLIT_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean PLAN_LOGGED = new AtomicBoolean();
    private static final AtomicBoolean PLAN_WARN_LOGGED = new AtomicBoolean();
    private static final LongAdder VERIFIED = new LongAdder();
    private static final LongAdder MISMATCHES = new LongAdder();
    private static final LongAdder PLAN_EVALS = new LongAdder();
    private static final LongAdder PLAN_VERIFIED = new LongAdder();
    private static final LongAdder PLAN_MISMATCHES = new LongAdder();
    private static volatile byte hooks; // ForeignHooks state

    // DensityFunctions.EndIslandDensityFunction is not accessible; it reads (x / 8, z / 8) only.
    private static final Class<?> END_ISLANDS = DensityFunctions.endIslands(0L).getClass();

    private ClimateColumns() {
    }

    /** The column mask for a vanilla (uncompiled) router. */
    public static byte decide(NoiseRouter router) {
        Walk walk = new Walk();
        int mask = 0;
        if (walk.yIndependent(router.temperature())) mask |= TEMPERATURE;
        if (walk.yIndependent(router.vegetation())) mask |= HUMIDITY;
        if (walk.yIndependent(router.continents())) mask |= CONTINENTALNESS;
        if (walk.yIndependent(router.erosion())) mask |= EROSION;
        if (walk.yIndependent(router.depth())) mask |= DEPTH;
        if (walk.yIndependent(router.ridges())) mask |= WEIRDNESS;
        if (mask != 0 && ENABLED && LOGGED.compareAndSet(false, true)) {
            LOGGER.info("[climate-columns] biome fill reuses per quart column: {}", describe(mask));
        }
        return (byte) mask;
    }

    /**
     * Splits a level sampler's vanilla (uncompiled) depth function into its y gradient and a
     * y-independent offset ({@link DepthSplit}), or null when it has another shape.
     */
    public static DepthSplit splitDepth(DensityFunction depth) {
        if (!ENABLED || !DEPTH_SPLIT) {
            return null;
        }
        while (true) {
            if (depth instanceof DensityFunctions.HolderHolder h) {
                depth = h.function().value();
            } else if (depth instanceof DensityFunctions.Marker m) {
                depth = m.wrapped();
            } else {
                break;
            }
        }
        if (!(depth instanceof DensityFunctions.TwoArgumentSimpleFunction f)
                || f.type() != DensityFunctions.TwoArgumentSimpleFunction.Type.ADD) {
            return null;
        }
        Walk walk = new Walk();
        DepthSplit split = null;
        if (f.argument1() instanceof DensityFunctions.YClampedGradient g && walk.yIndependent(f.argument2())) {
            split = new DepthSplit(g, f.argument2());
        } else if (f.argument2() instanceof DensityFunctions.YClampedGradient g && walk.yIndependent(f.argument1())) {
            split = new DepthSplit(g, f.argument1());
        }
        if (split != null && SPLIT_LOGGED.compareAndSet(false, true)) {
            LOGGER.info("[climate-columns] level sampler: depth = y gradient + offset, the offset once per column");
        }
        return split;
    }

    /**
     * Hoists a level sampler's vanilla (uncompiled) depth function into a per-column plan
     * ({@link DepthHoistedPlan}), or null when the plan is off or the depth has a shape the
     * plan does not cover — then the {@link DepthSplit} (or the plain compute) still applies.
     * Never throws: any failure during compilation falls back the same way.
     */
    public static DepthHoistedPlan compileDepthPlan(DensityFunction depth) {
        if (!ENABLED || !DEPTH_PLAN) {
            return null;
        }
        DepthHoistedPlan plan;
        try {
            plan = DepthHoistedPlan.compile(depth);
        } catch (Throwable t) {
            if (PLAN_WARN_LOGGED.compareAndSet(false, true)) {
                LOGGER.warn("[climate-columns] depth-plan compilation threw, falling back to the depth split", t);
            }
            return null;
        }
        if (plan != null && PLAN_LOGGED.compareAndSet(false, true)) {
            LOGGER.info("[climate-columns] level sampler: depth hoisted into a plan ({} 2D slots)", plan.slots2d().length);
        }
        return plan;
    }

    /** Records the mask decided for {@code router} (DFC: the compiled router, decided from its vanilla form). */
    public static void register(NoiseRouter router, byte mask) {
        MASKS.put(router, mask);
    }

    /** The mask for the router a climate sampler is built from; 0 when disabled or hooked. */
    public static byte maskFor(NoiseRouter router) {
        if (!ENABLED || !unhooked()) {
            return 0;
        }
        Byte mask = MASKS.get(router);
        if (mask == null) {
            mask = decide(router); // no DFC: the RandomState's router is the vanilla one
            MASKS.put(router, mask);
        }
        return mask;
    }

    /**
     * The mask for a level's own sampler, or -1 while it cannot be decided yet: whether another mod
     * hooks the sampler is known only once its classes have loaded, after the level's RandomState is built.
     */
    public static int levelMask(NoiseRouter router) {
        if (!ENABLED) {
            return 0;
        }
        unhooked();
        byte state = hooks;
        if (state == ForeignHooks.UNKNOWN) {
            return -1;
        }
        return state == ForeignHooks.CLEAR ? maskFor(router) : 0;
    }

    private static boolean unhooked() {
        byte state = hooks;
        if (state == ForeignHooks.UNKNOWN) {
            state = ForeignHooks.state("Per-column climate reuse (Climate.Sampler.sample)",
                    "net.minecraft.world.level.biome.Climate$Sampler#sample",
                    "net.minecraft.world.level.levelgen.NoiseChunk#cachedClimateSampler");
            if (state != ForeignHooks.UNKNOWN) {
                hooks = state;
            }
        }
        return state == ForeignHooks.CLEAR;
    }

    /** Starts column reuse for {@code sampler} on this thread; true if armed (then {@link #disarm} after). */
    public static boolean arm(Climate.Sampler sampler) {
        if (((Tagged) (Object) sampler).superchunk$columnMask() == 0) {
            return false;
        }
        Columns columns = ARMED.get();
        if (columns.sampler != null) {
            return false; // nested fill: leave the outer one armed
        }
        columns.sampler = sampler;
        java.util.Arrays.fill(columns.valid, false);
        return true;
    }

    public static void disarm() {
        ARMED.get().sampler = null;
    }

    /**
     * The target for quart (x, y, z), reusing this column's y-independent values; null when this
     * thread is not filling biomes with {@code sampler}.
     */
    public static Climate.TargetPoint sample(Climate.Sampler sampler, int mask, int x, int y, int z) {
        Columns c = ARMED.get();
        if (c.sampler != sampler) {
            return null;
        }
        DensityFunction.SinglePointContext ctx =
                new DensityFunction.SinglePointContext(QuartPos.toBlock(x), QuartPos.toBlock(y), QuartPos.toBlock(z));
        int slot = ((x & 3) << 2) | (z & 3);
        long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
        boolean hit = c.valid[slot] && c.keys[slot] == key;
        float[] v = c.values;
        int base = slot * 6;
        // Vanilla's order; a reused value is the one this column computed at its first cell.
        float temperature = hit && (mask & TEMPERATURE) != 0 ? v[base] : (float) sampler.temperature().compute(ctx);
        float humidity = hit && (mask & HUMIDITY) != 0 ? v[base + 1] : (float) sampler.humidity().compute(ctx);
        float continentalness = hit && (mask & CONTINENTALNESS) != 0 ? v[base + 2] : (float) sampler.continentalness().compute(ctx);
        float erosion = hit && (mask & EROSION) != 0 ? v[base + 3] : (float) sampler.erosion().compute(ctx);
        float depth = hit && (mask & DEPTH) != 0 ? v[base + 4] : (float) sampler.depth().compute(ctx);
        float weirdness = hit && (mask & WEIRDNESS) != 0 ? v[base + 5] : (float) sampler.weirdness().compute(ctx);
        if (!hit) {
            v[base] = temperature;
            v[base + 1] = humidity;
            v[base + 2] = continentalness;
            v[base + 3] = erosion;
            v[base + 4] = depth;
            v[base + 5] = weirdness;
            c.keys[slot] = key;
            c.valid[slot] = true;
        }
        Climate.TargetPoint target = Climate.target(temperature, humidity, continentalness, erosion, depth, weirdness);
        if (VERIFY) {
            Climate.TargetPoint vanilla = Climate.target((float) sampler.temperature().compute(ctx),
                    (float) sampler.humidity().compute(ctx), (float) sampler.continentalness().compute(ctx),
                    (float) sampler.erosion().compute(ctx), (float) sampler.depth().compute(ctx),
                    (float) sampler.weirdness().compute(ctx));
            VERIFIED.increment();
            if (!vanilla.equals(target)) {
                MISMATCHES.increment();
            }
        }
        return target;
    }

    /**
     * The target for quart (x, y, z) from a level's own sampler, reusing the y-independent values of
     * the last columns this thread asked it about. That sampler answers the biome lookups for chunks
     * that have no biomes yet ({@code getUncachedNoiseBiome}): one per block in Distant Horizons'
     * surface step, down the same column. The masked functions are pure functions of x and z, depth
     * reuses its offset the same way ({@link DepthSplit}), or its hoisted plan
     * ({@link DepthHoistedPlan}) when one was compiled, and the climate search still runs once per
     * lookup, so every target and biome is vanilla's.
     */
    public static Climate.TargetPoint sampleAnywhere(Climate.Sampler sampler, int mask, int x, int y, int z) {
        Last c = LAST.get();
        DensityFunction.SinglePointContext ctx =
                new DensityFunction.SinglePointContext(QuartPos.toBlock(x), QuartPos.toBlock(y), QuartPos.toBlock(z));
        if (c.sampler != sampler) {
            c.sampler = sampler;
            java.util.Arrays.fill(c.valid, false);
        }
        // A cell's corners alternate between neighbouring columns, so each of the 4x4 columns around has its own slot.
        int slot = ((x & 3) << 2) | (z & 3);
        long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
        boolean hit = c.valid[slot] && c.keys[slot] == key;
        float[] v = c.values;
        int base = slot * 6;
        float temperature = hit && (mask & TEMPERATURE) != 0 ? v[base] : (float) sampler.temperature().compute(ctx);
        float humidity = hit && (mask & HUMIDITY) != 0 ? v[base + 1] : (float) sampler.humidity().compute(ctx);
        float continentalness = hit && (mask & CONTINENTALNESS) != 0 ? v[base + 2] : (float) sampler.continentalness().compute(ctx);
        float erosion = hit && (mask & EROSION) != 0 ? v[base + 3] : (float) sampler.erosion().compute(ctx);
        float depth;
        boolean planDepth = false;
        DepthHoistedPlan plan;
        DepthSplit split;
        if (hit && (mask & DEPTH) != 0) {
            depth = v[base + 4];
        } else if ((mask & DEPTH) == 0 && (plan = ((Tagged) (Object) sampler).superchunk$depthPlan()) != null) {
            // The hoisted plan generalizes the split (a linear depth compiles to gradient + one slot):
            // its 2D slots were computed once for this column, and only the small Y-only tree runs per quart-Y.
            if (!hit) {
                DensityFunction[] slots = plan.slots2d();
                int planBase = slot * DepthHoistedPlan.MAX_DEPTH_SLOTS;
                for (int k = 0; k < slots.length; k++) {
                    c.planSlots[planBase + k] = slots[k].compute(ctx);
                }
            }
            depth = (float) plan.evaluate(QuartPos.toBlock(y), c.planSlots, slot * DepthHoistedPlan.MAX_DEPTH_SLOTS);
            planDepth = true;
            PLAN_EVALS.increment();
        } else if ((mask & DEPTH) == 0 && (split = ((Tagged) (Object) sampler).superchunk$depthSplit()) != null) {
            if (!hit) {
                c.offsets[slot] = split.offset.compute(ctx);
            }
            depth = (float) (split.gradient.compute(ctx) + c.offsets[slot]);
        } else {
            depth = (float) sampler.depth().compute(ctx);
        }
        float weirdness = hit && (mask & WEIRDNESS) != 0 ? v[base + 5] : (float) sampler.weirdness().compute(ctx);
        if (!hit) {
            v[base] = temperature;
            v[base + 1] = humidity;
            v[base + 2] = continentalness;
            v[base + 3] = erosion;
            v[base + 4] = depth;
            v[base + 5] = weirdness;
            c.keys[slot] = key;
            c.valid[slot] = true;
        }
        Climate.TargetPoint target = Climate.target(temperature, humidity, continentalness, erosion, depth, weirdness);
        if (VERIFY) {
            float vanillaDepth = (float) sampler.depth().compute(ctx);
            Climate.TargetPoint vanilla = Climate.target((float) sampler.temperature().compute(ctx),
                    (float) sampler.humidity().compute(ctx), (float) sampler.continentalness().compute(ctx),
                    (float) sampler.erosion().compute(ctx), vanillaDepth,
                    (float) sampler.weirdness().compute(ctx));
            VERIFIED.increment();
            if (!vanilla.equals(target)) {
                MISMATCHES.increment();
            }
            if (planDepth) {
                PLAN_VERIFIED.increment();
                if (Float.compare(vanillaDepth, depth) != 0) {
                    PLAN_MISMATCHES.increment();
                }
            }
        }
        return target;
    }

    public static void reportVerify() {
        long m = MISMATCHES.sum();
        LOGGER.info("[climate-columns] VERIFY: checked={} MISMATCHES={} -> {}", VERIFIED.sum(), m, m == 0 ? "PASS" : "FAIL");
        // The plan line only means something when the plan actually ran: checked=0 is
        // "not exercised", never a PASS (a silent fallback must not read as proven).
        long pv = PLAN_VERIFIED.sum();
        if (pv == 0) {
            LOGGER.info("[climate-columns] VERIFY depth-plan: not exercised ({} plan evaluations)", PLAN_EVALS.sum());
        } else {
            long pm = PLAN_MISMATCHES.sum();
            LOGGER.info("[climate-columns] VERIFY depth-plan: checked={} MISMATCHES={} -> {}", pv, pm, pm == 0 ? "PASS" : "FAIL");
        }
    }

    private static String describe(int mask) {
        StringBuilder b = new StringBuilder();
        String[] names = {"temperature", "humidity", "continentalness", "erosion", "depth", "weirdness"};
        for (int i = 0; i < names.length; i++) {
            if ((mask & (1 << i)) != 0) {
                b.append(b.length() == 0 ? "" : ", ").append(names[i]);
            }
        }
        return b.toString();
    }

    /** One thread's 4x4 quart columns of the chunk being filled. */
    private static final class Columns {
        Climate.Sampler sampler;
        final long[] keys = new long[16];
        final boolean[] valid = new boolean[16];
        final float[] values = new float[16 * 6];
    }

    /** One thread's last columns asked of a level's sampler ({@link #sampleAnywhere}), one per (x & 3, z & 3). */
    private static final class Last {
        Climate.Sampler sampler;
        final long[] keys = new long[16];
        final boolean[] valid = new boolean[16];
        final float[] values = new float[16 * 6];
        final double[] offsets = new double[16]; // the depth split's offset ({@link DepthSplit}) per column
        final double[] planSlots = new double[16 * DepthHoistedPlan.MAX_DEPTH_SLOTS]; // the depth plan's 2D slots per column
    }

    /** Whether a vanilla density function's value can depend on y (see the class comment). */
    static final class Walk {
        private final Map<DensityFunction, Boolean> known = new IdentityHashMap<>();

        boolean yIndependent(DensityFunction df) {
            Boolean k = this.known.get(df);
            if (k == null) {
                this.known.put(df, Boolean.FALSE); // a cycle reads as y-dependent
                k = this.yIndependentNew(df);
                this.known.put(df, k);
            }
            return k;
        }

        private boolean yIndependentNew(DensityFunction df) {
            if (df instanceof DensityFunctions.Noise noise && noise.yScale() != 0.0) {
                return false;
            }
            if (df instanceof DensityFunctions.ShiftedNoise noise && noise.yScale() != 0.0) {
                return false;
            }
            // Blending's density blend reads y; the beardifier is the chunk's own structures.
            if (df instanceof DensityFunctions.Shift || df instanceof DensityFunctions.YClampedGradient
                    || df instanceof DensityFunctions.WeirdScaledSampler || df instanceof BlendedNoise
                    || df instanceof DensityFunctions.BeardifierOrMarker || df instanceof DensityFunctions.BlendDensity) {
                return false;
            }
            List<DensityFunction> children = children(df);
            if (children == null) {
                return false;
            }
            for (DensityFunction child : children) {
                if (!this.yIndependent(child)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * What {@code df} evaluates at the same point, or null for a type not known here. Leaves read
         * only the point: noises (ShiftA/ShiftB at y = 0), constants, the end islands (x / 8, z / 8)
         * and the blend alpha/offset markers (per column). Cache markers read through to their input:
         * over a y-independent input every NoiseChunk cache returns the same value at every y.
         */
        private static List<DensityFunction> children(DensityFunction df) {
            if (df instanceof DensityFunctions.Constant || df instanceof DensityFunctions.Noise
                    || df instanceof DensityFunctions.ShiftA || df instanceof DensityFunctions.ShiftB
                    || df instanceof DensityFunctions.BlendAlpha || df instanceof DensityFunctions.BlendOffset
                    || df.getClass() == END_ISLANDS) {
                return List.of();
            }
            if (df instanceof DensityFunctions.Marker f) {
                return List.of(f.wrapped());
            }
            // A compiled function computes what its vanilla source does (DFC); read that source.
            if (df instanceof dev.superchunk.com.ishland.c2me.opts.dfc.common.gen.SubCompiledDensityFunction f) {
                DensityFunction source = f.superchunk$fallback();
                return source == null ? null : List.of(source);
            }
            if (df instanceof DensityFunctions.HolderHolder f) {
                return List.of(f.function().value());
            }
            if (df instanceof DensityFunctions.ShiftedNoise f) {
                return List.of(f.shiftX(), f.shiftY(), f.shiftZ());
            }
            if (df instanceof DensityFunctions.TwoArgumentSimpleFunction f) {
                return List.of(f.argument1(), f.argument2());
            }
            if (df instanceof DensityFunctions.PureTransformer f) {
                return List.of(f.input());
            }
            if (df instanceof DensityFunctions.RangeChoice f) {
                return List.of(f.input(), f.whenInRange(), f.whenOutOfRange());
            }
            if (df instanceof DensityFunctions.Spline f) {
                List<DensityFunction> coordinates = new ArrayList<>();
                splineCoordinates(f.spline(), coordinates);
                return coordinates;
            }
            // Tectonic (dev.worldgen.tectonic) density functions — slice 2 (PR2),
            // ported from gpu-pregenerator's ClimateAstAnalyzer
            // .evaluateTectonicYIndependence (MIT, by James-bb-ALT), with the
            // asymmetry fixed: all four nodes are handled here, including
            // ConfigNoise, which gpu-pregenerator's compileTectonicDepthExpr omits.
            // ConfigNoise samples its noise at fixed y (yScale 0 in the port's
            // model), so it is y-independent iff its shiftX/shiftZ are. Any other
            // Tectonic node (or a reflective failure) returns null -> conservative
            // y-dependent, exactly as before this slice.
            //
            // POR CONFIRMAR: the Tectonic method names (input/min/max/shiftX/shiftZ)
            // are taken from gpu-pregenerator's reflective handling only; there is
            // no Tectonic jar on this VM to confirm them against.
            if (df.getClass().getName().startsWith("dev.worldgen.tectonic.worldgen.densityfunction.")) {
                return tectonicChildren(df);
            }
            return null;
        }

        /**
         * Children of a Tectonic density function, by simple name, or null when the
         * node type is unknown or a reflective read fails (conservative: y-dependent).
         */
        private static List<DensityFunction> tectonicChildren(DensityFunction df) {
            try {
                Class<?> cls = df.getClass();
                switch (cls.getSimpleName()) {
                    case "ConfigConstant":
                        return List.of();
                    case "ConfigClamp":
                        return List.of(
                                (DensityFunction) cls.getMethod("input").invoke(df),
                                (DensityFunction) cls.getMethod("min").invoke(df),
                                (DensityFunction) cls.getMethod("max").invoke(df));
                    case "Invert":
                        return List.of((DensityFunction) cls.getMethod("input").invoke(df));
                    case "ConfigNoise":
                        return List.of(
                                (DensityFunction) cls.getMethod("shiftX").invoke(df),
                                (DensityFunction) cls.getMethod("shiftZ").invoke(df));
                    default:
                        return null;
                }
            } catch (Throwable ignored) {
                return null;
            }
        }

        private static void splineCoordinates(CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> spline,
                                              List<DensityFunction> out) {
            if (spline instanceof CubicSpline.Multipoint<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> multipoint) {
                out.add(multipoint.coordinate().function().value());
                for (CubicSpline<DensityFunctions.Spline.Point, DensityFunctions.Spline.Coordinate> value : multipoint.values()) {
                    splineCoordinates(value, out);
                }
            }
        }
    }
}
