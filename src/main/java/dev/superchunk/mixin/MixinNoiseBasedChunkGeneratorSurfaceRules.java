package dev.superchunk.mixin;

import dev.superchunk.worldgen.SurfaceRuleNormalizer;
import net.minecraft.core.Registry;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Hooks surface-rule specialization into {@link NoiseBasedChunkGenerator#buildSurface}.
 *
 * <p>The hook sits upstream of {@code SurfaceSystem.buildSurface} on purpose: the 7-argument
 * {@code buildSurface} overload receives no {@link WorldGenRegion}, and without the region there
 * is no 1-quart Voronoi border of neighbour chunks — specializing only with the chunk's own
 * biomes would be wrong, because the Voronoi makes neighbour biomes appear in the border columns.
 * So the {@link WorldGenRegion} overload captures the region in a thread-local at HEAD, the
 * 7-argument overload captures the chunk the same way, and the {@code surfaceRule()} call inside
 * the 7-argument overload is redirected through
 * {@link SurfaceRuleNormalizer#specializeForChunk}. Both thread-locals are cleared at RETURN so
 * no chunk or region leaks to the next worldgen step on the same worker thread.
 *
 * <p>With {@code -Dsuperchunk.worldgen.surfaceRuleNormalize} off (the default), the redirect
 * returns the original rule untouched: byte-identical behaviour. Ported from gpu-pregenerator's
 * {@code NoiseBasedChunkGeneratorMixin} surface-rule part (MIT, by James-bb-ALT); the dormant /
 * telemetry calls of the original were cut.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinNoiseBasedChunkGeneratorSurfaceRules {

    @Unique
    private static final ThreadLocal<WorldGenRegion> SUPERCHUNK$SURFACE_REGION = new ThreadLocal<>();

    @Unique
    private static final ThreadLocal<ChunkAccess> SUPERCHUNK$SURFACE_CHUNK = new ThreadLocal<>();

    @Inject(
            method = "buildSurface(Lnet/minecraft/server/level/WorldGenRegion;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/chunk/ChunkAccess;)V",
            at = @At("HEAD")
    )
    private void superchunk$onBuildSurfaceRegionHead(
            WorldGenRegion level,
            StructureManager structureManager,
            RandomState randomState,
            ChunkAccess chunk,
            CallbackInfo ci
    ) {
        SUPERCHUNK$SURFACE_REGION.set(level);
    }

    @Inject(
            method = "buildSurface(Lnet/minecraft/server/level/WorldGenRegion;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/chunk/ChunkAccess;)V",
            at = @At("RETURN")
    )
    private void superchunk$onBuildSurfaceRegionReturn(
            WorldGenRegion level,
            StructureManager structureManager,
            RandomState randomState,
            ChunkAccess chunk,
            CallbackInfo ci
    ) {
        SUPERCHUNK$SURFACE_REGION.remove();
    }

    @Inject(
            method = "buildSurface(Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/world/level/levelgen/WorldGenerationContext;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/biome/BiomeManager;Lnet/minecraft/core/Registry;Lnet/minecraft/world/level/levelgen/blending/Blender;)V",
            at = @At("HEAD")
    )
    private void superchunk$onBuildSurfaceHead(
            ChunkAccess chunk,
            WorldGenerationContext context,
            RandomState randomState,
            StructureManager structureManager,
            BiomeManager biomeManager,
            Registry<Biome> biomes,
            Blender blender,
            CallbackInfo ci
    ) {
        SUPERCHUNK$SURFACE_CHUNK.set(chunk);
    }

    @Inject(
            method = "buildSurface(Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/world/level/levelgen/WorldGenerationContext;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/biome/BiomeManager;Lnet/minecraft/core/Registry;Lnet/minecraft/world/level/levelgen/blending/Blender;)V",
            at = @At("RETURN")
    )
    private void superchunk$onBuildSurfaceReturn(
            ChunkAccess chunk,
            WorldGenerationContext context,
            RandomState randomState,
            StructureManager structureManager,
            BiomeManager biomeManager,
            Registry<Biome> biomes,
            Blender blender,
            CallbackInfo ci
    ) {
        SUPERCHUNK$SURFACE_CHUNK.remove();
    }

    @Redirect(
            method = "buildSurface(Lnet/minecraft/world/level/chunk/ChunkAccess;Lnet/minecraft/world/level/levelgen/WorldGenerationContext;Lnet/minecraft/world/level/levelgen/RandomState;Lnet/minecraft/world/level/StructureManager;Lnet/minecraft/world/level/biome/BiomeManager;Lnet/minecraft/core/Registry;Lnet/minecraft/world/level/levelgen/blending/Blender;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/NoiseGeneratorSettings;surfaceRule()Lnet/minecraft/world/level/levelgen/SurfaceRules$RuleSource;"
            )
    )
    private SurfaceRules.RuleSource superchunk$normalizeSurfaceRule(NoiseGeneratorSettings settings) {
        return SurfaceRuleNormalizer.specializeForChunk(
                settings.surfaceRule(),
                SUPERCHUNK$SURFACE_REGION.get(),
                SUPERCHUNK$SURFACE_CHUNK.get());
    }
}
