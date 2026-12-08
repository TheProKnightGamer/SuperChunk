package dev.superchunk.api.sparse;

import dev.superchunk.com.ishland.c2me.opts.dfc.common.gen.SubCompiledDensityFunction;
import dev.superchunk.gpu.OpenCLBackend;
import dev.superchunk.gpu.dfc.GpuDensityFunction;
import dev.superchunk.gpu.dfc.GpuDfcDelegate;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.DensityFunction;

import java.util.concurrent.Semaphore;

/**
 * Optional sparse GPU terrain-sampling service for LOD generators (DH Turbo).
 * Batches multiple columns into a single OpenCL dispatch with backpressure,
 * numerical zero-crossing CPU revalidation, and automatic CPU fallback.
 */
public final class SparseTerrainSampler {
    private static final int MAX_INFLIGHT = 8;
    private static final int MAX_BATCH_POINTS = 65_536;
    private static final int MIN_GPU_POINTS = 256;
    private static final double ZERO_CROSSING_EPSILON = 1.0e-3;
    private static final Semaphore INFLIGHT = new Semaphore(MAX_INFLIGHT);

    private SparseTerrainSampler() {
    }

    public static boolean isGpuAvailable(DensityFunction density) {
        return resolveGpu(density) != null;
    }

    /**
     * Evaluates surface heights for all columns in {@code request}.
     * Uses batched OpenCL when available and beneficial; otherwise falls back cleanly to CPU.
     */
    public static SparseSampleResult sampleColumns(SparseSampleRequest request) {
        int cols = request.columnCount();
        int[] heights = new int[cols];
        int cellH = Math.max(1, request.cellHeight());
        int minY = request.minY();
        int maxY = request.maxY();

        GpuDfcDelegate delegate = resolveDelegate(request.density());
        GpuDensityFunction gpu = delegate != null ? delegate.gpu() : null;
        if (gpu == null || !OpenCLBackend.isAvailable()) {
            return cpuFallback(request, heights, 0);
        }

        // Probe a focused vertical band around sea/hint levels in one batched GPU dispatch
        int bandHalf = 64;
        int yLow = Math.max(minY, Math.floorDiv(request.hintY() - bandHalf - minY, cellH) * cellH + minY);
        int yHigh = Math.min(maxY - cellH, yLow + 2 * bandHalf);
        int levels = Math.max(1, (yHigh - yLow) / cellH + 1);
        int totalPoints = cols * levels;

        if (totalPoints < MIN_GPU_POINTS || totalPoints > MAX_BATCH_POINTS || !INFLIGHT.tryAcquire()) {
            return cpuFallback(request, heights, 0);
        }

        try {
            int[] xs = new int[totalPoints];
            int[] ys = new int[totalPoints];
            int[] zs = new int[totalPoints];
            double[] densities = new double[totalPoints];

            int idx = 0;
            for (int gz = 0; gz < request.height(); gz++) {
                int bz = request.minZ() + gz * request.spacing();
                for (int gx = 0; gx < request.width(); gx++) {
                    int bx = request.minX() + gx * request.spacing();
                    for (int l = 0; l < levels; l++) {
                        xs[idx] = bx;
                        ys[idx] = yLow + l * cellH;
                        zs[idx] = bz;
                        idx++;
                    }
                }
            }

            if (!delegate.fill(densities, xs, ys, zs)) {
                return cpuFallback(request, heights, 0);
            }

            int revalidated = 0;
            DensityFunction df = request.density();
            for (int c = 0; c < cols; c++) {
                int base = c * levels;
                int bx = xs[base];
                int bz = zs[base];
                int foundY = Integer.MIN_VALUE;

                for (int l = levels - 1; l >= 0; l--) {
                    double d = densities[base + l];
                    if (Math.abs(d) < ZERO_CROSSING_EPSILON) {
                        d = df.compute(new DensityFunction.SinglePointContext(bx, ys[base + l], bz));
                        densities[base + l] = d;
                        revalidated++;
                    }
                    if (d > 0.0) {
                        if (l == levels - 1) {
                            // Band ceiling still solid: refine upward on CPU
                            foundY = cpuSearchColumn(df, bx, bz, ys[base + l], minY, maxY, cellH);
                            revalidated++;
                        } else {
                            double highVal = densities[base + l + 1];
                            double blocks = d / (d - highVal) * cellH;
                            foundY = ys[base + l] + Math.min(cellH, (int) Math.ceil(blocks));
                        }
                        break;
                    }
                }
                if (foundY == Integer.MIN_VALUE) {
                    foundY = cpuSearchColumn(df, bx, bz, yLow, minY, maxY, cellH);
                    revalidated++;
                }
                heights[c] = foundY;
            }
            return new SparseSampleResult(heights, true, totalPoints, revalidated);
        } catch (Throwable t) {
            return cpuFallback(request, heights, 0);
        } finally {
            INFLIGHT.release();
        }
    }

    private static SparseSampleResult cpuFallback(SparseSampleRequest request, int[] heights, int revalidated) {
        int cellH = Math.max(1, request.cellHeight());
        int hint = request.hintY();
        DensityFunction df = request.density();
        for (int gz = 0; gz < request.height(); gz++) {
            int bz = request.minZ() + gz * request.spacing();
            for (int gx = 0; gx < request.width(); gx++) {
                int bx = request.minX() + gx * request.spacing();
                int y = cpuSearchColumn(df, bx, bz, hint, request.minY(), request.maxY(), cellH);
                heights[gz * request.width() + gx] = y;
                hint = y;
            }
        }
        return new SparseSampleResult(heights, false, 0, revalidated + request.columnCount());
    }

    private static int cpuSearchColumn(DensityFunction df, int x, int z, int hintY, int minY, int maxY, int cellH) {
        int y = Mth.clamp(Math.floorDiv(hintY - minY, cellH) * cellH + minY, minY, maxY - cellH);
        double value = df.compute(new DensityFunction.SinglePointContext(x, y, z));
        if (value > 0.0) {
            while (true) {
                int above = y + cellH;
                if (above >= maxY) {
                    return maxY;
                }
                double next = df.compute(new DensityFunction.SinglePointContext(x, above, z));
                if (next <= 0.0) {
                    double blocks = value / (value - next) * cellH;
                    return y + Math.min(cellH, (int) Math.ceil(blocks));
                }
                y = above;
                value = next;
            }
        } else {
            while (true) {
                int below = y - cellH;
                if (below < minY) {
                    return minY;
                }
                double next = df.compute(new DensityFunction.SinglePointContext(x, below, z));
                if (next > 0.0) {
                    double blocks = next / (next - value) * cellH;
                    return below + Math.min(cellH, (int) Math.ceil(blocks));
                }
                y = below;
                value = next;
            }
        }
    }

    private static GpuDfcDelegate resolveDelegate(DensityFunction density) {
        if (density instanceof SubCompiledDensityFunction compiled) {
            return compiled.c2me$getGpuDelegate();
        }
        return null;
    }

    private static GpuDensityFunction resolveGpu(DensityFunction density) {
        GpuDfcDelegate delegate = resolveDelegate(density);
        return delegate != null && OpenCLBackend.isAvailable() ? delegate.gpu() : null;
    }
}
