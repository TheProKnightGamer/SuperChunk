package dev.superchunk.gpu.dfc;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Standalone regression checks for {@link GpuChunkBatcher}'s 2D Morton Z-order
 * batch sorting and teleport epoch priority helpers (no OpenCL device required).
 */
public final class GpuChunkBatcherMortonEpochTest {
    private static int checks;

    private GpuChunkBatcherMortonEpochTest() {}

    public static void main(String[] args) {
        morton2DOrders2x2BlockContiguously();
        morton2DHandlesNegativeAndWorldBorderCoordsWithoutCollisions();
        comparePriorityPutsNewerEpochFirstThenMortonOrder();
        bumpSharedEpochIsNullSafeWhenNoBatcherInitialized();
        System.out.println("PASS: GpuChunkBatcherMortonEpochTest (" + checks + " checks)");
    }

    private static void morton2DOrders2x2BlockContiguously() {
        long m00 = GpuChunkBatcher.morton2D(0, 0);
        long m10 = GpuChunkBatcher.morton2D(1, 0);
        long m01 = GpuChunkBatcher.morton2D(0, 1);
        long m11 = GpuChunkBatcher.morton2D(1, 1);

        eq(m00 + 1, m10, "morton(1,0) == morton(0,0)+1");
        eq(m00 + 2, m01, "morton(0,1) == morton(0,0)+2");
        eq(m00 + 3, m11, "morton(1,1) == morton(0,0)+3");
    }

    private static void morton2DHandlesNegativeAndWorldBorderCoordsWithoutCollisions() {
        // World border ±30M blocks / 16 = ±1,875,000 chunks (< 2^21 = 2,097,152)
        int[] coords = {-1_875_000, -1024, -2, -1, 0, 1, 2, 1024, 1_875_000};
        Set<Long> seen = new HashSet<>();
        for (int cx : coords) {
            for (int cz : coords) {
                long code = GpuChunkBatcher.morton2D(cx, cz);
                check(code >= 0L, "Morton code must be non-negative for (" + cx + "," + cz + ")");
                check(seen.add(code), "Collision at (" + cx + "," + cz + ")");
            }
        }
    }

    private static void comparePriorityPutsNewerEpochFirstThenMortonOrder() {
        // Newer epoch beats older epoch even with a larger Morton code.
        int c = GpuChunkBatcher.comparePriority(
                2L, 100 << 4, 100 << 4,
                1L, 0, 0,
                true);
        check(c < 0, "epoch 2 must sort before epoch 1");

        // Same epoch sorts by ascending 2D Morton order (groups 2x2 neighbours).
        List<int[]> chunks = new ArrayList<>(List.of(
                new int[]{1, 1}, new int[]{10, 10}, new int[]{0, 1},
                new int[]{10, 11}, new int[]{0, 0}, new int[]{11, 10},
                new int[]{1, 0}, new int[]{11, 11}
        ));
        chunks.sort((a, b) -> GpuChunkBatcher.comparePriority(
                1L, a[0] << 4, a[1] << 4,
                1L, b[0] << 4, b[1] << 4,
                true));

        int[][] expected = {
                {0, 0}, {1, 0}, {0, 1}, {1, 1},
                {10, 10}, {11, 10}, {10, 11}, {11, 11}
        };
        for (int i = 0; i < expected.length; i++) {
            check(Arrays.equals(expected[i], chunks.get(i)),
                    "index " + i + " expected " + Arrays.toString(expected[i]) + " got " + Arrays.toString(chunks.get(i)));
        }
    }

    private static void bumpSharedEpochIsNullSafeWhenNoBatcherInitialized() {
        if (GpuChunkBatcher.shared() == null) {
            eq(0L, GpuChunkBatcher.bumpSharedEpoch(), "bumpSharedEpoch() when SHARED is null");
        }
    }

    private static void eq(long expected, long actual, String msg) {
        check(expected == actual, msg + " (expected=" + expected + ", actual=" + actual + ")");
    }

    private static void check(boolean cond, String msg) {
        checks++;
        if (!cond) {
            throw new AssertionError("FAILED: " + msg);
        }
    }
}
