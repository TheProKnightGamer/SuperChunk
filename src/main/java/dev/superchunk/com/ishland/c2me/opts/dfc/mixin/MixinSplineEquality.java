package dev.superchunk.com.ishland.c2me.opts.dfc.mixin;

import net.minecraft.util.CubicSpline;
import net.minecraft.util.ToFloatFunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Value equality for {@code CubicSpline.Multipoint} (upstream C2ME; split out of
 * {@link MixinSplineImplementation} 2026-11-26). The record's generated {@code equals} compares its
 * {@code float[]} components by reference, so two splines with the same numbers are different keys.
 * Comparing the arrays' contents lets the density compiler and the GPU kernels share one copy of
 * value-identical splines; equal components give identical outputs, so nothing else changes.
 *
 * <p>These two methods replace the record's own, without {@code @Overwrite}, as upstream wrote
 * them. They stay when the speed-up mixin gives way to another mod's hook.
 */
@Mixin(CubicSpline.Multipoint.class)
public abstract class MixinSplineEquality<C, I extends ToFloatFunction<C>> {

    @Shadow @Final private I coordinate;

    @Shadow @Final private float[] locations;

    @Shadow @Final private List<CubicSpline<C, I>> values;

    @Shadow @Final private float[] derivatives;

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        CubicSpline.Multipoint<?, ?> that = (CubicSpline.Multipoint<?, ?>) o;
        return Objects.equals(coordinate, that.coordinate()) && Arrays.equals(locations, that.locations())
                && Objects.equals(values, that.values()) && Arrays.equals(derivatives, that.derivatives());
    }

    @Override
    public int hashCode() {
        int result = 1;

        result = 31 * result + Objects.hashCode(coordinate);
        result = 31 * result + Arrays.hashCode(locations);
        result = 31 * result + Objects.hashCode(values);
        result = 31 * result + Arrays.hashCode(derivatives);

        return result;
    }
}
