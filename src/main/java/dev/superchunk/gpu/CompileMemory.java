package dev.superchunk.gpu;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * How much memory the OpenCL driver's compiler may take, for {@link CLProgramCache}'s build guard.
 *
 * <p>The compiler runs inside this process and allocates outside the Java heap, so what counts is
 * memory the operating system can still hand out: what it reports as available, capped by what a
 * container or service limit (cgroup) leaves, less the part of the Java heap that is not in use yet
 * (the game fills it later) and a reserve for everything else on the machine.
 *
 * <p>Measured 2026-12-05 (RTX 3070, driver 595, {@code -cl-nv-opt-level=1}, cold builds outside the
 * game with {@code tools/compilebench.c}, peak resident memory less the 0.3 GB an idle OpenCL context
 * takes; real programs of Terralith 2.5.4 and of a heavy terrain datapack):
 * <pre>
 *   inlined   compiler memory   per inlined byte   build time
 *     52 MB        0.35 GB            6.6               7 s
 *    113 MB        0.62 GB            5.5              18 s
 *    173 MB        1.45 GB            8.4              36 s
 *    204 MB        1.74 GB            8.5              60 s
 *    345 MB        2.36 GB            6.8              65 s
 *    373 MB        0.88 GB            2.4              32 s
 *   1119 MB        5.75 GB            5.1             235 s
 * </pre>
 * The inlined size is an upper bound on what the compiler expands (it does not inline a large
 * function at every call site), so programs of one size differ by a factor of three.
 * {@link #BYTES_PER_INLINED_CHAR} is the worst of those with 40% on top, because other drivers
 * were not measured.
 */
final class CompileMemory {

    /** Compiler memory expected per character of inlined program (see the class comment). */
    static final long BYTES_PER_INLINED_CHAR = 12L;
    /** Left alone for the rest of the machine after the compiler's share. */
    static final long RESERVE_BYTES = 2L << 30;
    /** Build time per inlined megabyte, for the log line only (it depends on the CPU). */
    static final double SECONDS_PER_INLINED_MB = 0.2;

    private static final Path PROC_MEMINFO = Path.of("/proc/meminfo");
    private static final Path PROC_CGROUP = Path.of("/proc/self/cgroup");
    private static final Path CGROUP_ROOT = Path.of("/sys/fs/cgroup");
    /** A limit at or above this is "no limit" (cgroup v1 reports about 2^63 for none). */
    private static final long NO_LIMIT = 1L << 60;

    private CompileMemory() {
    }

    /** Bytes the driver's compiler is expected to need for a program of that inlined size. */
    static long compilerBytes(long inlinedChars) {
        return inlinedChars >= Long.MAX_VALUE / BYTES_PER_INLINED_CHAR
                ? Long.MAX_VALUE : inlinedChars * BYTES_PER_INLINED_CHAR;
    }

    /**
     * Whether a build expected to need {@code compilerBytes} fits: in what is available now, less
     * the heap the game has yet to fill, less the reserve. Unknown availability (negative) never fits.
     */
    static boolean fits(long compilerBytes, long availableBytes, long heapStillToFill) {
        return availableBytes >= 0
                && compilerBytes <= availableBytes - Math.max(0L, heapStillToFill) - RESERVE_BYTES;
    }

    /** Memory a native allocation in this process can still get, in bytes; -1 when it cannot be told. */
    static long availableBytes() {
        try {
            if (Files.isReadable(PROC_MEMINFO)) {
                long available = memAvailable(Files.readAllLines(PROC_MEMINFO));
                if (available < 0) {
                    return -1L;
                }
                long cgroup = Files.isReadable(PROC_CGROUP)
                        ? cgroupHeadroom(Files.readAllLines(PROC_CGROUP), CGROUP_ROOT) : Long.MAX_VALUE;
                return Math.min(available, cgroup);
            }
            java.lang.management.OperatingSystemMXBean bean =
                    java.lang.management.ManagementFactory.getOperatingSystemMXBean();
            if (bean instanceof com.sun.management.OperatingSystemMXBean os) {
                long free = os.getFreeMemorySize();
                if (free <= 0L) {
                    return -1L;
                }
                if (System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
                    // On Windows this is what the process can still commit (page file included in
                    // the total, the other processes' commitments taken off): the harder limit.
                    long commit = os.getFreeSwapSpaceSize();
                    if (commit > 0L) {
                        free = Math.min(free, commit);
                    }
                }
                return free;
            }
        } catch (Throwable ignored) {
            // no /proc, no management classes, a security manager: unknown
        }
        return -1L;
    }

    /**
     * Hands back to the operating system what the driver's compiler has freed. The C library
     * (glibc) keeps freed memory for later, and the next build does not get to use it: built one
     * after the other in one process, two programs of 1.1 GB peaked at 9.9 GB against 6.0 GB for one,
     * and a server stayed 4 GB larger after one such build. This runs the JVM's own
     * {@code System.trim_native_heap} command (glibc only; JDK 17.0.9 and later). Anywhere else it
     * does nothing.
     *
     * @return what the command reported ("RSS+Swap: 9.4G->5.1G ..."), or null when there is none
     */
    static String returnFreedMemory() {
        try {
            Object result = java.lang.management.ManagementFactory.getPlatformMBeanServer().invoke(
                    new javax.management.ObjectName("com.sun.management:type=DiagnosticCommand"),
                    "systemTrimNativeHeap", new Object[]{new String[0]}, new String[]{String[].class.getName()});
            if (result == null) {
                return null;
            }
            String text = result.toString().trim();
            int colon = text.indexOf(':');
            return text.startsWith("Trim native heap") && colon >= 0 ? text.substring(colon + 1).trim() : text;
        } catch (Throwable t) {
            return null; // no such command on this JVM or system
        }
    }

    /** The part of the Java heap the game can still grow into: the limit less what is in use. */
    static long heapStillToFill() {
        Runtime runtime = Runtime.getRuntime();
        long max = runtime.maxMemory();
        if (max == Long.MAX_VALUE) {
            return 0L;
        }
        return Math.max(0L, max - (runtime.totalMemory() - runtime.freeMemory()));
    }

    /** {@code MemAvailable} of a {@code /proc/meminfo}, in bytes; -1 when the line is missing. */
    static long memAvailable(List<String> meminfo) {
        for (String line : meminfo) {
            if (line.startsWith("MemAvailable:")) {
                String[] parts = line.trim().split("\\s+");
                try {
                    return Long.parseLong(parts[1]) * 1024L;
                } catch (RuntimeException e) {
                    return -1L;
                }
            }
        }
        return -1L;
    }

    /**
     * What the memory limits on this process's control groups leave, in bytes:
     * {@code Long.MAX_VALUE} without a limit. Every group from the process's own up to the root of
     * the mount counts (a limit on a parent binds too), version 2 ({@code memory.max},
     * {@code memory.high}) and version 1 ({@code memory.limit_in_bytes}). Page cache counts as free
     * (the kernel drops it on demand); memory-backed files do not.
     *
     * @param procCgroup the lines of {@code /proc/self/cgroup}
     * @param root       where the control groups are mounted ({@code /sys/fs/cgroup})
     */
    static long cgroupHeadroom(List<String> procCgroup, Path root) {
        long headroom = Long.MAX_VALUE;
        for (String line : procCgroup) {
            String[] parts = line.split(":", 3);
            if (parts.length < 3) {
                continue;
            }
            if (parts[1].isEmpty()) {
                headroom = Math.min(headroom, walk(root, parts[2], true));
            } else if (List.of(parts[1].split(",")).contains("memory")) {
                headroom = Math.min(headroom, walk(root.resolve("memory"), parts[2], false));
            }
        }
        return headroom;
    }

    private static long walk(Path root, String group, boolean v2) {
        long headroom = Long.MAX_VALUE;
        Path base = root.normalize();
        Path dir = base.resolve(group.startsWith("/") ? group.substring(1) : group).normalize();
        if (!dir.startsWith(base)) {
            dir = base; // a path that leads out of the mount (seen from inside a container)
        }
        while (true) {
            long limit = v2
                    ? Math.min(readLimit(dir.resolve("memory.max")), readLimit(dir.resolve("memory.high")))
                    : readLimit(dir.resolve("memory.limit_in_bytes"));
            if (limit < NO_LIMIT) {
                long used = readLong(dir.resolve(v2 ? "memory.current" : "memory.usage_in_bytes"));
                if (used >= 0L) {
                    headroom = Math.min(headroom, Math.max(0L, limit - used + droppableCache(dir, v2)));
                }
            }
            if (dir.equals(base) || dir.getParent() == null) {
                return headroom;
            }
            dir = dir.getParent();
        }
    }

    /** Page cache of the group that the kernel can drop: file pages less memory-backed ones. */
    private static long droppableCache(Path dir, boolean v2) {
        long file = 0L;
        long shmem = 0L;
        try {
            for (String line : Files.readAllLines(dir.resolve("memory.stat"))) {
                String[] parts = line.split(" ");
                if (parts.length != 2) {
                    continue;
                }
                if (parts[0].equals(v2 ? "file" : "total_cache")) {
                    file = Long.parseLong(parts[1]);
                } else if (parts[0].equals(v2 ? "shmem" : "total_shmem")) {
                    shmem = Long.parseLong(parts[1]);
                }
            }
        } catch (IOException | RuntimeException e) {
            return 0L;
        }
        return Math.max(0L, file - shmem);
    }

    /** A limit file's value; {@code Long.MAX_VALUE} for "max", a missing file or anything unreadable. */
    private static long readLimit(Path file) {
        long value = readLong(file);
        return value < 0L ? Long.MAX_VALUE : value;
    }

    /** A file holding one number; -1 when it is missing or holds something else ("max"). */
    private static long readLong(Path file) {
        try {
            if (!Files.isReadable(file)) {
                return -1L;
            }
            return Long.parseLong(Files.readString(file).trim());
        } catch (IOException | RuntimeException e) {
            return -1L;
        }
    }
}
