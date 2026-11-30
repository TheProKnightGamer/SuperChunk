package dev.superchunk.mixin;

import net.minecraft.world.level.levelgen.VerticalAnchor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** Accessor for the package-private {@code SurfaceRules.YConditionSource} (used by {@code DeepSurfaceRules}). */
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$YConditionSource")
public interface ISurfaceYConditionAccess {

    @Accessor("anchor")
    VerticalAnchor superchunk$anchor();

    @Accessor("surfaceDepthMultiplier")
    int superchunk$surfaceDepthMultiplier();

    @Accessor("addStoneDepth")
    boolean superchunk$addStoneDepth();
}
