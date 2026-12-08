package dev.superchunk.api.sparse;

import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Batched sparse terrain-height sampling request from an external LOD generator (e.g. DH Turbo)
 * without requiring full chunk creation.
 */
public record SparseSampleRequest(
        int minX,
        int minZ,
        int spacing,
        int width,
        int height,
        int minY,
        int maxY,
        int cellHeight,
        int hintY,
        DensityFunction density
) {
    public int columnCount() {
        return width * height;
    }
}
