package dev.superchunk.mixin;

import dev.superchunk.worldgen.EndIslandCache;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Gives each {@code SimplexNoise} a place for its {@link EndIslandCache} (null unless the End asks). */
@Mixin(SimplexNoise.class)
public abstract class MixinSimplexNoiseIslandCache implements EndIslandCache.Holder {

    @Unique
    private volatile EndIslandCache superchunk$endIslandCache;

    @Override
    public EndIslandCache superchunk$islandCache() {
        return this.superchunk$endIslandCache;
    }

    @Override
    public void superchunk$setIslandCache(EndIslandCache cache) {
        this.superchunk$endIslandCache = cache;
    }
}
