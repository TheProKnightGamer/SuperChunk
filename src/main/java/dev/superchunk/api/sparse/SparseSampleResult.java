package dev.superchunk.api.sparse;

/**
 * Result of a sparse batched terrain height evaluation.
 */
public record SparseSampleResult(
        int[] heights,
        boolean fromGpu,
        int gpuEvaluatedPoints,
        int cpuRevalidatedPoints
) {
}
