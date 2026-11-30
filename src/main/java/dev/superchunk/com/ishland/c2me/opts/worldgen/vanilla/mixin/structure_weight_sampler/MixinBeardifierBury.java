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
     * <p>FORGE 1.20.1 PORT: 1.20.1's signature is {@code (int,int,int)} taking RAW SIGNED
     * block offsets with the y-halving inside ({@code Mth.length(x, y/2.0, z)} →
     * {@code Mth.clampedMap(d, 0, 6, 1, 0)}); 1.21.x moved to pre-scaled non-negative
     * doubles. Same early-out idea, adapted: |x| or |z| &gt; 6 ⇒ length &gt; 6 ⇒ 0.0
     * without the sqrt. The computed branch is bit-identical to vanilla 1.20.1
     * ({@code clampedMap(d,0,6,1,0)} ≡ {@code 1 - d/6} for d in [0,6], 0 beyond).
     */
    @Overwrite
    protected static double getBuryContribution(int x, int y, int z) {
        if (x > 6 || x < -6 || z > 6 || z < -6) {
            return 0.0;
        }
        // Exact vanilla operand order (Mth.lengthSquared: (x*x + y2*y2) + z*z) so the
        // rounding — and therefore the terrain — is BIT-identical to 1.20.1 vanilla.
        double dx = x;
        double hy = (double) y / 2.0;
        double dz = z;
        double d = Math.sqrt(dx * dx + hy * hy + dz * dz);
        if (d > 6.0) {
            return 0.0;
        } else {
            return 1.0 - d / 6.0;
        }
    }
}
