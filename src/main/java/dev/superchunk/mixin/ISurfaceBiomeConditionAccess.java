package dev.superchunk.mixin;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * Accessor for the package-private {@code SurfaceRules.BiomeConditionSource} (used by
 * {@code SurfaceRuleNormalizer}). The record component in Minecraft 1.20.1 is {@code biomes}.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.SurfaceRules$BiomeConditionSource")
public interface ISurfaceBiomeConditionAccess {

    @Accessor("biomes")
    List<ResourceKey<Biome>> superchunk$biomeKeys();
}
