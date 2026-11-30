package dev.superchunk.chunkio;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFile;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;

/**
 * Implemented on {@code RegionFileStorage}: a lookup that does not create the region file.
 *
 * <p>The game's {@code getRegionFile} opens the file with {@code CREATE}, so asking whether a chunk
 * is on disk leaves an empty {@code r.x.z.mca} behind when the region was never written. Vanilla
 * mostly hides this because it soon saves a chunk into every region it reads. The chunk system
 * here reads further: every chunk it loads, down to the outermost ones that only get structure
 * starts, asks for the old-chunk (blending) bits of the regions within 7 chunks
 * ({@code BlendingInfoUtil}), where vanilla asks only from chunks that reach the biome stage. A
 * loaded area that ended within 7 chunks of a region border therefore left a ring of empty region
 * files around the world (measured 2026-11-27: 12 around a 4-region pregen, none without
 * SuperChunk).
 *
 * <p>A region file that does not exist holds no chunks, so a read answers "not on disk" and a
 * delete has nothing to clear; only a write creates the file. Stands down (reads create the file,
 * as in vanilla) when another mod has a mixin in {@code RegionFileStorage} or {@code RegionFile},
 * since such a mod may keep the data somewhere the game's path does not name.
 * {@code -Dsuperchunk.chunkio.existingRegionLookup=false} turns it off.
 */
public interface ExistingRegionFiles {

    boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.chunkio.existingRegionLookup", "true"));

    /** The region file holding {@code pos}; {@code null} when it is not open and not on disk. */
    @Nullable
    RegionFile superchunk$existingRegionFile(ChunkPos pos) throws IOException;
}
