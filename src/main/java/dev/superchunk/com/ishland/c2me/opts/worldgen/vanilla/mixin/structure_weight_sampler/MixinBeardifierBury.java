package dev.superchunk.com.ishland.c2me.opts.worldgen.vanilla.mixin.structure_weight_sampler;

import net.minecraft.world.level.levelgen.Beardifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

/**
 * C2ME's faster {@code Beardifier.getBuryContribution} (split out of
 * {@link MixinStructureWeightSampler} 2026-11-26). It is the one method of the beardifier that is
 * replaced outright, and it adds nothing else, so it gives way on its own when another mod hooks
 * the method ({@code dev.superchunk.OverwriteStandDown}): vanilla's method then runs, with the same
 * result, and the beard reach, tables and GPU terms in the main mixin are untouched.
 */
@Mixin(Beardifier.class)
public abstract class MixinBeardifierBury {

    /**
     * @author ishland
     * @reason optimize impl
     *
     * <p>Declared {@code protected} to match the target's (NeoForge-widened) visibility —
     * a {@code private} overwrite of a protected method logs a "Static binding violation"
     * warning on every worldgen thread's first classload.
     */
    @Overwrite
    protected static double getBuryContribution(double x, double y, double z) {
        // SuperChunk: provably-zero early-out before the sqrt. Callers pass non-negative,
        // already-scaled horizontal distances (BURY: x=m, z=n; ENCAPSULATE: x=m/2, z=n/2),
        // so x,z >= 0. If either exceeds 6 then x*x+y*y+z*z > 36 => d > 6 => the result is
        // 0.0 — identical to the computed branch below, just without the sqrt. (y is left to
        // the sqrt since it can be negative and is rarely the limiting axis.)
        if (x > 6.0 || z > 6.0) {
            return 0.0;
        }
        double d = Math.sqrt(x * x + y * y + z * z);
        if (d > 6.0) {
            return 0.0;
        } else {
            return 1.0 - d / 6.0;
        }
    }
}
