package dev.superchunk.gpu.dfc;

import dev.superchunk.com.ishland.c2me.base.mixin.access.IChunkAccessNoiseChunk;
import dev.superchunk.com.ishland.c2me.base.mixin.access.INoiseBasedChunkGenerator;
import dev.superchunk.gpu.OpenCLBackend;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.status.ChunkStep;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.blending.Blender;

/**
 * Creates the {@code NoiseChunk} of a chunk that reaches the noise step without one, so that it can
 * join a GPU batch like the others.
 *
 * <p><b>Why.</b> {@link GpuBatchPrefetch} derives a chunk's lattice from the {@code NoiseChunk} its
 * biome step made. A chunk saved and unloaded between the two steps (the rim of what was generated
 * so far) comes back without it, was skipped, and had its noise filled on the CPU: 2.8% of the
 * chunks of a pregeneration.
 *
 * <p><b>Why identical.</b> The noise step creates one with these arguments when there is none, and
 * takes the one that is there otherwise. Its dependencies are met by now, so the structure starts it
 * reads are the same. Only for the vanilla generator class: a subclass may never ask for one.
 *
 * <p>Kill switch {@code -Dsuperchunk.gpu.earlyNoiseChunk=false}.
 */
public final class EarlyNoiseChunk {

    private static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.gpu.earlyNoiseChunk", "true"));

    private EarlyNoiseChunk() {
    }

    /** Never throws: whatever goes wrong here goes wrong in the noise step too, which reports it. */
    public static void create(ServerLevel level, ChunkGenerator generator, ChunkStep step,
                              StaticCache2D<GenerationChunkHolder> chunks, ChunkAccess chunk) {
        if (!ENABLED || ((IChunkAccessNoiseChunk) chunk).superchunk$getNoiseChunk() != null
                || generator.getClass() != NoiseBasedChunkGenerator.class || ChunkGridCache.liveBatcher() == null) {
            return;
        }
        try {
            final WorldGenRegion region = new WorldGenRegion(level, chunks, step, chunk);
            final Blender blender = Blender.of(region);
            final StructureManager structures = level.structureManager().forWorldGenRegion(region);
            chunk.getOrCreateNoiseChunk(c -> ((INoiseBasedChunkGenerator) generator)
                    .superchunk$createNoiseChunk(c, structures, blender, level.getChunkSource().randomState()));
        } catch (Throwable t) {
            OpenCLBackend.LOGGER.debug("[SuperChunk-GPU] [batch] no early NoiseChunk for {}", chunk.getPos(), t);
        }
    }
}
