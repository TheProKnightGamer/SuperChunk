package dev.superchunk.worldgen;

import dev.superchunk.com.ishland.c2me.opts.dfc.common.gen.SubCompiledDensityFunction;
import net.minecraft.util.KeyDispatchDataCodec;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * A depth density function hoisted into per-column 2D slots plus a small Y-only expression tree.
 *
 * <p>Ported from gpu-pregenerator's {@code ClimateAstAnalyzer} (MIT, by James-bb-ALT) — the
 * {@code DepthExpr} tree, {@code compileDepthExpr} and {@code DepthHoistedPlan} record — adapted
 * to SuperChunk: the origin reads node fields through Mixin accessors, this port reads them with
 * {@code instanceof} on the vanilla record types (the same destructuring
 * {@code McToAst} already uses), and Y-independence is decided by the existing
 * {@link ClimateColumns.Walk} instead of re-porting {@code checkYIndependent}.
 *
 * <p>How it is used: {@link ClimateColumns#compileDepthPlan} compiles a level sampler's vanilla
 * depth once per dimension; {@link ClimateColumns#sampleAnywhere} then computes the plan's slots
 * once per quart column and evaluates only the small tree per quart-Y. Any depth shape this
 * compiler does not cover returns {@code null} from {@link #compile} and the caller falls back
 * to the {@link ClimateColumns.DepthSplit} (or the plain {@code compute()}), never to a wrong
 * value. A plan that compiles is bit-identical to the vanilla function: slots are stored as
 * {@code double} (unlike the origin's {@code float} slot cache) so the final {@code (float)}
 * cast in {@code sampleAnywhere} sees exactly the double vanilla computed.
 *
 * <p>Covered node shapes (the frequent operations): constants, {@code y_clamped_gradient},
 * y-independent subtrees as slots (up to {@link #MAX_DEPTH_SLOTS}, deduplicated by identity
 * then by value), {@code blend_density} as a passthrough, {@code clamp}, {@code mul}/{@code add}
 * with a constant argument, binary {@code add}/{@code mul}/{@code min}/{@code max}, the six
 * {@code mapped} operations, and {@code range_choice}. Splines, shifts, caches and any other
 * node type fail compilation and fall back.
 *
 * <p>POR CONFIRMAR: the Tectonic method names ({@code value}/{@code input}/{@code min}/
 * {@code max}) and node shapes below are only as coded in gpu-pregenerator — there is no
 * Tectonic jar on this VM to confirm them against. A missing method or a non-record node
 * makes the reflective branch return {@code null} (fallback), never a wrong kernel value.
 * Note the origin's asymmetry is kept deliberately: {@code ConfigNoise} is NOT compiled
 * here (only {@code ConfigConstant}/{@code Invert}/{@code ConfigClamp}), matching the
 * origin's {@code compileTectonicDepthExpr}; a y-independent {@code ConfigNoise} subtree can
 * still become a slot through {@link ClimateColumns.Walk} once the Tectonic branch of
 * slice 2 is merged.
 */
public record DepthHoistedPlan(DensityFunction[] slots2d, DepthExpr root) {

    /** Maximum 2D slots per plan (same cap as the origin's column cache). */
    public static final int MAX_DEPTH_SLOTS = 8;

    private static final int MAX_DEPTH = 128;

    /** Class-name prefix of Tectonic's density-function nodes (see POR CONFIRMAR above). */
    private static final String TECTONIC_PREFIX = "dev.worldgen.tectonic.worldgen.densityfunction.";

    private static volatile boolean codecsInitialized = false;
    private static KeyDispatchDataCodec<? extends DensityFunction> codecAdd;
    private static KeyDispatchDataCodec<? extends DensityFunction> codecMul;

    /** Evaluates the hoisted depth at {@code blockY}, reading slots from {@code slotValues}. */
    public double evaluate(int blockY, double[] slotValues, int slotOffset) {
        return root.eval(blockY, slotValues, slotOffset);
    }

    /**
     * Compiles {@code depth} into a plan, or {@code null} when it has a shape this port does
     * not cover (or is null). Never throws for a well-formed function: an unsupported node
     * simply fails compilation and the caller falls back.
     */
    public static DepthHoistedPlan compile(DensityFunction depth) {
        if (depth == null) {
            return null;
        }
        ensureCodecsInitialized();
        List<DensityFunction> slots = new ArrayList<>(4);
        Map<DensityFunction, Integer> slotMap = new IdentityHashMap<>();
        ClimateColumns.Walk walk = new ClimateColumns.Walk();
        DepthExpr expr = compileDepthExpr(depth, slots, slotMap, walk, 0);
        if (expr == null) {
            return null;
        }
        return new DepthHoistedPlan(slots.toArray(DensityFunction[]::new), expr);
    }

    /** A Y-only expression: either a constant, one hoisted 2D slot, a gradient, or a combination. */
    public sealed interface DepthExpr permits
            ConstExpr, SlotExpr, YGradExpr, ClampExpr, MulOrAddExpr,
            Ap2Expr, MappedExpr, RangeChoiceExpr, ReciprocalExpr {
        double eval(int blockY, double[] slotValues, int slotOffset);
    }

    public record ConstExpr(double value) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            return value;
        }
    }

    public record SlotExpr(int slotIdx) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            return slotValues[slotOffset + slotIdx];
        }
    }

    public record YGradExpr(int fromY, int toY, double fromVal, double toVal) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            return Mth.clampedMap((double) blockY, fromY, toY, fromVal, toVal);
        }
    }

    public record ClampExpr(DepthExpr in, double min, double max) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            return Mth.clamp(in.eval(blockY, slotValues, slotOffset), min, max);
        }
    }

    public record MulOrAddExpr(boolean isMul, DepthExpr in, double arg) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            double v = in.eval(blockY, slotValues, slotOffset);
            return isMul ? v * arg : v + arg;
        }
    }

    /** Binary op codes: 0 add, 1 mul, 2 min, 3 max. */
    public record Ap2Expr(int op, DepthExpr a, DepthExpr b) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            double av = a.eval(blockY, slotValues, slotOffset);
            double bv = b.eval(blockY, slotValues, slotOffset);
            return switch (op) {
                case 0 -> av + bv;
                case 1 -> av * bv;
                case 2 -> Math.min(av, bv);
                case 3 -> Math.max(av, bv);
                default -> throw new IllegalStateException("Unknown Ap2 op: " + op);
            };
        }
    }

    /** Mapped op codes: 0 abs, 1 square, 2 cube, 3 half-negative, 4 quarter-negative, 5 squeeze. */
    public record MappedExpr(int op, DepthExpr in) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            double v = in.eval(blockY, slotValues, slotOffset);
            return switch (op) {
                case 0 -> Math.abs(v);
                case 1 -> v * v;
                case 2 -> v * v * v;
                case 3 -> v > 0.0 ? v : v * 0.5;
                case 4 -> v > 0.0 ? v : v * 0.25;
                case 5 -> {
                    double d = Mth.clamp(v, -1.0, 1.0);
                    yield d / 2.0 - d * d * d / 24.0;
                }
                default -> throw new IllegalStateException("Unknown Mapped op: " + op);
            };
        }
    }

    public record RangeChoiceExpr(
            DepthExpr input,
            double minInclusive,
            double maxExclusive,
            DepthExpr inRange,
            DepthExpr outRange
    ) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            double v = input.eval(blockY, slotValues, slotOffset);
            if (v >= minInclusive && v < maxExclusive) {
                return inRange.eval(blockY, slotValues, slotOffset);
            }
            return outRange.eval(blockY, slotValues, slotOffset);
        }
    }

    public record ReciprocalExpr(DepthExpr in) implements DepthExpr {
        @Override
        public double eval(int blockY, double[] slotValues, int slotOffset) {
            return 1.0 / in.eval(blockY, slotValues, slotOffset);
        }
    }

    private static DepthExpr compileDepthExpr(
            DensityFunction rawNode,
            List<DensityFunction> slots,
            Map<DensityFunction, Integer> slotMap,
            ClimateColumns.Walk walk,
            int depth
    ) {
        if (rawNode == null || depth >= MAX_DEPTH) {
            return null;
        }
        DensityFunction node = unwrap(rawNode, depth);
        if (node == null) {
            return null;
        }
        if (node instanceof DensityFunctions.Constant c) {
            return new ConstExpr(c.value());
        }
        if (node instanceof DensityFunctions.YClampedGradient g) {
            return new YGradExpr(g.fromY(), g.toY(), g.fromValue(), g.toValue());
        }
        if (walk.yIndependent(node)) {
            Integer existing = slotMap.get(node);
            if (existing == null) {
                for (int i = 0; i < slots.size(); i++) {
                    if (slots.get(i).equals(node)) {
                        existing = i;
                        break;
                    }
                }
            }
            if (existing == null) {
                if (slots.size() >= MAX_DEPTH_SLOTS) {
                    return null;
                }
                existing = slots.size();
                slots.add(node);
            }
            slotMap.put(node, existing);
            slotMap.put(rawNode, existing);
            return new SlotExpr(existing);
        }

        if (node instanceof DensityFunctions.BlendDensity bd) {
            return compileDepthExpr(bd.input(), slots, slotMap, walk, depth + 1);
        }
        if (node instanceof DensityFunctions.Clamp cl) {
            DepthExpr in = compileDepthExpr(cl.input(), slots, slotMap, walk, depth + 1);
            return in != null ? new ClampExpr(in, cl.minValue(), cl.maxValue()) : null;
        }
        if (node instanceof DensityFunctions.TwoArgumentSimpleFunction ap2) {
            // DensityFunctions.MulOrAdd is package-private in 1.20.1, but implements
            // TwoArgumentSimpleFunction with argument1() = constant(arg) and argument2() = input.
            KeyDispatchDataCodec<? extends DensityFunction> c = node.codec();
            if (c == codecAdd || c == codecMul) {
                DensityFunction arg1 = ap2.argument1();
                if (arg1.minValue() == arg1.maxValue()) {
                    DepthExpr in = compileDepthExpr(ap2.argument2(), slots, slotMap, walk, depth + 1);
                    if (in == null) {
                        return null;
                    }
                    return new MulOrAddExpr(c == codecMul, in, arg1.minValue());
                }
            }
            int op = switch (ap2.type()) {
                case ADD -> 0;
                case MUL -> 1;
                case MIN -> 2;
                case MAX -> 3;
            };
            DepthExpr a = compileDepthExpr(ap2.argument1(), slots, slotMap, walk, depth + 1);
            if (a == null) {
                return null;
            }
            DepthExpr b = compileDepthExpr(ap2.argument2(), slots, slotMap, walk, depth + 1);
            return b != null ? new Ap2Expr(op, a, b) : null;
        }
        if (node instanceof DensityFunctions.Mapped mapped) {
            int op = switch (mapped.type()) {
                case ABS -> 0;
                case SQUARE -> 1;
                case CUBE -> 2;
                case HALF_NEGATIVE -> 3;
                case QUARTER_NEGATIVE -> 4;
                case SQUEEZE -> 5;
            };
            DepthExpr in = compileDepthExpr(mapped.input(), slots, slotMap, walk, depth + 1);
            return in != null ? new MappedExpr(op, in) : null;
        }
        if (node instanceof DensityFunctions.RangeChoice rc) {
            DepthExpr in = compileDepthExpr(rc.input(), slots, slotMap, walk, depth + 1);
            DepthExpr inRange = in != null ? compileDepthExpr(rc.whenInRange(), slots, slotMap, walk, depth + 1) : null;
            DepthExpr outRange = inRange != null ? compileDepthExpr(rc.whenOutOfRange(), slots, slotMap, walk, depth + 1) : null;
            return outRange != null
                    ? new RangeChoiceExpr(in, rc.minInclusive(), rc.maxExclusive(), inRange, outRange)
                    : null;
        }
        if (node.getClass().getName().startsWith(TECTONIC_PREFIX)) {
            return compileTectonicDepthExpr(node, slots, slotMap, walk, depth);
        }
        return null;
    }

    /**
     * Tectonic nodes in a depth tree, mirroring the origin's {@code compileTectonicDepthExpr}.
     * POR CONFIRMAR: method names ({@code value}/{@code input}/{@code min}/{@code max}) and
     * record shapes are only as coded in gpu-pregenerator; any reflective failure returns
     * null and the caller falls back.
     */
    private static DepthExpr compileTectonicDepthExpr(
            DensityFunction node,
            List<DensityFunction> slots,
            Map<DensityFunction, Integer> slotMap,
            ClimateColumns.Walk walk,
            int depth
    ) {
        try {
            Class<?> cls = node.getClass();
            String simpleName = cls.getSimpleName();
            return switch (simpleName) {
                case "ConfigConstant" -> new ConstExpr((double) cls.getMethod("value").invoke(node));
                case "Invert" -> {
                    DepthExpr in = compileDepthExpr((DensityFunction) cls.getMethod("input").invoke(node), slots, slotMap, walk, depth + 1);
                    yield in != null ? new ReciprocalExpr(in) : null;
                }
                case "ConfigClamp" -> {
                    DepthExpr in = compileDepthExpr((DensityFunction) cls.getMethod("input").invoke(node), slots, slotMap, walk, depth + 1);
                    DepthExpr minE = in != null ? compileDepthExpr((DensityFunction) cls.getMethod("min").invoke(node), slots, slotMap, walk, depth + 1) : null;
                    DepthExpr maxE = minE != null ? compileDepthExpr((DensityFunction) cls.getMethod("max").invoke(node), slots, slotMap, walk, depth + 1) : null;
                    yield maxE != null ? new Ap2Expr(3, minE, new Ap2Expr(2, in, maxE)) : null;
                }
                default -> null;
            };
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Unwraps holders, markers and compiled wrappers to the density function they stand for,
     * mirroring the origin's {@code unwrap} (which read the DFC fallback reflectively; here it
     * is the same codebase, so the compiled wrapper is unwrapped directly).
     */
    private static DensityFunction unwrap(DensityFunction node, int depth) {
        DensityFunction current = node;
        for (int i = depth; i < MAX_DEPTH && current != null; i++) {
            if (current instanceof DensityFunctions.HolderHolder hh) {
                current = hh.function().value();
                continue;
            }
            if (current instanceof DensityFunctions.MarkerOrMarked mm) {
                if (mm.type() == DensityFunctions.Marker.Type.Interpolated) {
                    return null;
                }
                current = mm.wrapped();
                continue;
            }
            if (current instanceof SubCompiledDensityFunction f) {
                DensityFunction next = f.superchunk$fallback();
                if (next != null && next != current) {
                    current = next;
                    continue;
                }
            }
            String name = current.getClass().getName();
            if (name.startsWith("net.minecraft.world.level.levelgen.NoiseChunk$")) {
                try {
                    Method m = current.getClass().getMethod("wrapped");
                    Object next = m.invoke(current);
                    if (next instanceof DensityFunction df && df != current) {
                        current = df;
                        continue;
                    }
                } catch (Throwable ignored) {
                }
            }
            break;
        }
        return current;
    }

    private static void ensureCodecsInitialized() {
        if (codecsInitialized) {
            return;
        }
        DensityFunction z = DensityFunctions.zero();
        codecAdd = DensityFunctions.add(z, z).codec();
        codecMul = DensityFunctions.mul(z, z).codec();
        codecsInitialized = true;
    }
}
