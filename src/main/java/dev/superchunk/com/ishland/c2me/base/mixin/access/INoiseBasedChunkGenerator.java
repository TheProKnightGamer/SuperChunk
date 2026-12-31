package dev.superchunk.com.ishland.c2me.base.mixin.access;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/** SuperChunk GPU: lets {@code EarlyNoiseChunk} create a chunk's sampler the way the generator's own steps do. */
@Mixin(NoiseBasedChunkGenerator.class)
public interface INoiseBasedChunkGenerator {

    @Invoker("createNoiseChunk")
    NoiseChunk superchunk$createNoiseChunk(ChunkAccess chunk, StructureManager structureManager, Blender blender, RandomState random);
}
