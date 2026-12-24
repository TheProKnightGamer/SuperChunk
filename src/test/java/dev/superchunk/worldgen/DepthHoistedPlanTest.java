package dev.superchunk.worldgen;

import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/**
 * Standalone regression checks for {@link DepthHoistedPlan}, adapted from
 * gpu-pregenerator's {@code ClimateAstAnalyzerTest} (MIT, by James-bb-ALT) and extended to
 * compile real density functions and compare bit-exact against vanilla {@code compute()}.
 *
 * <p>SuperChunk tests are standalone {@code main()} programs (no JUnit on the test classpath), so
 * the assertions here are explicit {@link #check} calls. Register as
 * {@code depthHoistedPlanRegressionTest} in {@code build.gradle} to run it under
 * {@code ./gradlew check}.
 *
 * <p>Every compilable case asserts the plan exists (a {@code null} plan here is a FAIL, not a
 * silent fallback — the fallback is what the production wiring does, and it must be proven
 * separately in-game via the verify counters). The comparison is bit-exact
 * ({@link Double#compare}): slots are stored as {@code double}, so a compiled plan must
 * reproduce the vanilla double at every Y, with the slots computed once at y = 0.
 */
public final class DepthHoistedPlanTest {

    private static final long SEED = 0x5C0FFEEL;

    private static int checks;

    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        try {
            Bootstrap.bootStrap();
        } catch (Throwable ignored) {
            // The factories used below do not need a full bootstrap.
        }

        linearVanillaDepth();
        clampedDepth();
        mulAddAp2();
        minMaxDepth();
        mappedDepth();
        rangeChoiceDepth();
        noiseSlots();
        slotDedup();
        constantDepth();
        blendDensityPassthrough();
        unsupportedDepth();
        nullDepth();
        killSwitchOffByDefault();
        exprUnits();

        System.out.println("DepthHoistedPlanTest: " + checks + " checks passed");
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("DepthHoistedPlanTest: " + msg);
        }
    }

    private static void checkExact(double expected, double actual, String msg) {
        check(Double.compare(expected, actual) == 0,
                msg + " (expected " + expected + ", got " + actual + ")");
    }

    private static DensityFunction.NoiseHolder noiseHolder(long salt) {
        RandomSource rng = new XoroshiroRandomSource(SEED ^ salt);
        NormalNoise nn = NormalNoise.create(rng, -7, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0);
        @SuppressWarnings("unchecked")
        Holder<NormalNoise.NoiseParameters> params = Holder.direct(nn.parameters());
        return new DensityFunction.NoiseHolder(params, nn);
    }

    private static DensityFunction yGradient() {
        return DensityFunctions.yClampedGradient(-64, 320, 1.5, -1.5);
    }

    /**
     * Compiles {@code depth}, computes its slots once at (37, 0, -53), and checks the plan
     * evaluates bit-exact against vanilla {@code compute()} at every Y in the list.
     * Y = 64 and Y = 192 hit the range-choice boundaries of the gradient (0.5 and -0.5).
     */
    private static DepthHoistedPlan evalPlanVsVanilla(String name, DensityFunction depth) {
        DepthHoistedPlan plan = DepthHoistedPlan.compile(depth);
        check(plan != null, name + ": plan compiled (a null plan is a FAIL here, not a fallback)");
        double[] slots = new double[DepthHoistedPlan.MAX_DEPTH_SLOTS];
        DensityFunction.SinglePointContext slotCtx = new DensityFunction.SinglePointContext(37, 0, -53);
        for (int k = 0; k < plan.slots2d().length; k++) {
            slots[k] = plan.slots2d()[k].compute(slotCtx);
        }
        for (int y : new int[]{-128, -64, -32, 0, 64, 160, 192, 320, 384}) {
            double expected = depth.compute(new DensityFunction.SinglePointContext(37, y, -53));
            checkExact(expected, plan.evaluate(y, slots, 0), name + ": bit-exact at y=" + y);
        }
        return plan;
    }

    private static void linearVanillaDepth() {
        DensityFunction depth = DensityFunctions.add(yGradient(), DensityFunctions.constant(0.25));
        DepthHoistedPlan plan = evalPlanVsVanilla("linear", depth);
        check(plan.slots2d().length == 0, "linear depth with constant offset folds inline (0 slots), got " + plan.slots2d().length);
    }

    private static void clampedDepth() {
        DensityFunction depth = new DensityFunctions.Clamp(
                DensityFunctions.add(yGradient(), DensityFunctions.constant(0.25)), -1.0, 1.0);
        evalPlanVsVanilla("clamped", depth);
    }

    private static void mulAddAp2() {
        DensityFunction depth = DensityFunctions.add(
                DensityFunctions.mul(yGradient(), DensityFunctions.constant(2.0)),
                DensityFunctions.constant(0.5));
        evalPlanVsVanilla("mul-add", depth);
    }

    private static void minMaxDepth() {
        DensityFunction depth = DensityFunctions.min(
                DensityFunctions.max(yGradient(), DensityFunctions.constant(-1.0)),
                DensityFunctions.constant(1.0));
        evalPlanVsVanilla("min-max", depth);
    }

    private static void mappedDepth() {
        for (DensityFunctions.Mapped.Type type : new DensityFunctions.Mapped.Type[]{
                DensityFunctions.Mapped.Type.ABS, DensityFunctions.Mapped.Type.SQUARE,
                DensityFunctions.Mapped.Type.CUBE, DensityFunctions.Mapped.Type.HALF_NEGATIVE,
                DensityFunctions.Mapped.Type.QUARTER_NEGATIVE, DensityFunctions.Mapped.Type.SQUEEZE}) {
            DensityFunction depth = DensityFunctions.Mapped.create(type, yGradient());
            evalPlanVsVanilla("mapped-" + type, depth);
        }
    }

    private static void rangeChoiceDepth() {
        DensityFunction depth = DensityFunctions.rangeChoice(yGradient(), -0.5, 0.5,
                DensityFunctions.add(yGradient(), DensityFunctions.constant(0.25)),
                DensityFunctions.constant(-0.75));
        evalPlanVsVanilla("range-choice", depth);
    }

    private static void noiseSlots() {
        DensityFunction noise = new DensityFunctions.Noise(noiseHolder(0x1), 0.5, 0.0);
        DepthHoistedPlan plan = evalPlanVsVanilla("noise-slot",
                DensityFunctions.add(yGradient(), noise));
        check(plan.slots2d().length == 1, "noise slot: 1 slot, got " + plan.slots2d().length);

        DensityFunction shifted = new DensityFunctions.ShiftedNoise(
                new DensityFunctions.Noise(noiseHolder(0x2), 1.0, 0.0),
                DensityFunctions.constant(0.0),
                new DensityFunctions.Noise(noiseHolder(0x3), 1.0, 0.0),
                0.25, 0.0, noiseHolder(0x4));
        plan = evalPlanVsVanilla("shifted-noise-slot", DensityFunctions.add(yGradient(), shifted));
        check(plan.slots2d().length == 1, "shifted-noise slot: 1 slot, got " + plan.slots2d().length);

        DensityFunction shifts = DensityFunctions.add(
                new DensityFunctions.ShiftA(noiseHolder(0x5)),
                new DensityFunctions.ShiftB(noiseHolder(0x6)));
        plan = evalPlanVsVanilla("shift-a-b-slots", DensityFunctions.add(yGradient(), shifts));
        check(plan.slots2d().length == 1, "shiftA+shiftB subtrees fold into 1 y-independent slot, got " + plan.slots2d().length);
    }

    private static void slotDedup() {
        DensityFunction depth = DensityFunctions.add(yGradient(),
                DensityFunctions.add(DensityFunctions.constant(0.25), DensityFunctions.constant(0.25)));
        DepthHoistedPlan plan = evalPlanVsVanilla("dedup-constants", depth);
        check(plan.slots2d().length == 1, "equal constants share 1 slot, got " + plan.slots2d().length);

        DensityFunction noise = new DensityFunctions.Noise(noiseHolder(0x7), 0.5, 0.0);
        plan = evalPlanVsVanilla("dedup-same-noise", DensityFunctions.add(yGradient(),
                DensityFunctions.add(noise, noise)));
        check(plan.slots2d().length == 1, "same noise instance shares 1 slot, got " + plan.slots2d().length);
    }

    private static void constantDepth() {
        DepthHoistedPlan plan = evalPlanVsVanilla("constant", DensityFunctions.constant(0.75));
        check(plan.slots2d().length == 0, "constant depth compiles to ConstExpr (0 slots), got " + plan.slots2d().length);
        double[] slots = new double[DepthHoistedPlan.MAX_DEPTH_SLOTS];
        slots[0] = 0.75;
        for (int y : new int[]{-128, 0, 320}) {
            checkExact(0.75, plan.evaluate(y, slots, 0), "constant depth is 0.75 at y=" + y);
        }
    }

    private static void blendDensityPassthrough() {
        DepthHoistedPlan plan = evalPlanVsVanilla("blend-density",
                DensityFunctions.blendDensity(yGradient()));
        check(plan.slots2d().length == 0, "blend-density of a gradient has 0 slots, got " + plan.slots2d().length);
    }

    private static void unsupportedDepth() {
        check(DepthHoistedPlan.compile(DensityFunctions.interpolated(yGradient())) == null,
                "interpolated wrapper does not compile");
        check(DepthHoistedPlan.compile(new DensityFunctions.Noise(noiseHolder(0x8), 0.5, 0.5)) == null,
                "y-dependent noise root does not compile");
        check(DepthHoistedPlan.compile(new DensityFunctions.Shift(noiseHolder(0x9))) == null,
                "Shift root does not compile");
    }

    private static void nullDepth() {
        check(DepthHoistedPlan.compile(null) == null, "null depth compiles to null");
    }

    private static void killSwitchOffByDefault() {
        check(!ClimateColumns.DEPTH_PLAN, "depth plan is OFF by default (no system property set)");
        DensityFunction depth = DensityFunctions.add(yGradient(), DensityFunctions.constant(0.25));
        check(ClimateColumns.compileDepthPlan(depth) == null,
                "compileDepthPlan returns null while the flag is off");
        check(DepthHoistedPlan.compile(depth) != null,
                "the compiler itself accepts the same depth (the flag, not the compiler, blocks it)");
    }

    private static void exprUnits() {
        double[] empty = new double[0];
        checkExact(0.25,
                new DepthHoistedPlan.ReciprocalExpr(new DepthHoistedPlan.ConstExpr(4.0)).eval(0, empty, 0),
                "reciprocal of 4.0");
        checkExact(6.0,
                new DepthHoistedPlan.MulOrAddExpr(true, new DepthHoistedPlan.ConstExpr(2.0), 3.0).eval(0, empty, 0),
                "mul-or-add (mul)");
        checkExact(5.0,
                new DepthHoistedPlan.MulOrAddExpr(false, new DepthHoistedPlan.ConstExpr(2.0), 3.0).eval(0, empty, 0),
                "mul-or-add (add)");
        double d = 0.5;
        checkExact(d / 2.0 - d * d * d / 24.0,
                new DepthHoistedPlan.MappedExpr(5, new DepthHoistedPlan.ConstExpr(0.5)).eval(0, empty, 0),
                "squeeze(0.5)");
        checkExact(1.5,
                new DepthHoistedPlan.YGradExpr(-64, 320, 1.5, -1.5).eval(-128, empty, 0),
                "gradient clamps below fromY");
        checkExact(-1.5,
                new DepthHoistedPlan.YGradExpr(-64, 320, 1.5, -1.5).eval(400, empty, 0),
                "gradient clamps above toY");
        checkExact(Mth.clampedMap(16.0, -64, 320, 1.5, -1.5),
                new DepthHoistedPlan.YGradExpr(-64, 320, 1.5, -1.5).eval(16, empty, 0),
                "gradient matches Mth.clampedMap mid-range");
    }
}
