package dev.superchunk.gpu;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * The rule that decides whether an OpenCL program goes to the driver's compiler
 * ({@link CLProgramCache}, {@link CompileMemory}, {@link KernelInlineEstimate}), without a driver:
 * the size estimate on a program with a shared subtree, the limit setting, the size classes, the
 * memory arithmetic, and the reading of {@code /proc/meminfo} and of control-group limits from a
 * tree of files built for the test (version 2 and 1, a limit on a parent, the soft limit, page
 * cache, a container's view, a path leading out of the mount).
 */
public final class KernelBuildGuardTest {

    private static final long GB = 1L << 30;
    private static final long MB = 1_000_000L;
    private static int cases;

    public static void main(String[] args) throws IOException {
        estimate();
        limitSetting();
        sizeClasses();
        memoryRule();
        meminfo();
        controlGroups();
        thisMachine();
        System.out.println("KernelBuildGuardTest: " + cases + " cases");
    }

    private static void estimate() {
        String leaf = "double leaf(double x) { return x * 2.0 + 1.0; }\n";
        String mid = "double mid(double x) { return leaf(x) + leaf(x + 1.0) + leaf(x + 2.0); }\n";
        String top = "__kernel void k(__global double* o) { o[0] = mid(1.0) + mid(2.0); }\n";
        long leafBody = " return x * 2.0 + 1.0; ".length();
        long midBody = " return leaf(x) + leaf(x + 1.0) + leaf(x + 2.0); ".length();
        long topBody = " o[0] = mid(1.0) + mid(2.0); ".length();
        long expected = topBody + 2 * (midBody + 3 * leafBody);
        check(KernelInlineEstimate.maxInlinedChars(leaf + mid + top) == expected, "a shared subtree counts once per call site");
        check(KernelInlineEstimate.maxInlinedChars(leaf) == leafBody, "a single function is its own size");
        check(KernelInlineEstimate.maxInlinedChars("") == 0L, "an empty program is 0");
    }

    private static void limitSetting() {
        check(CLProgramCache.parseLimit(null) == -1L, "unset goes by memory");
        check(CLProgramCache.parseLimit("") == -1L, "empty goes by memory");
        check(CLProgramCache.parseLimit(" Auto ") == -1L, "auto goes by memory");
        check(CLProgramCache.parseLimit("0") == 0L, "0 is no limit");
        check(CLProgramCache.parseLimit("-3") == 0L, "negative is no limit");
        check(CLProgramCache.parseLimit("800") == 800L * MB, "a number is a fixed limit in MB");
        check(CLProgramCache.parseLimit("lots") == -1L, "anything else goes by memory");
    }

    private static void sizeClasses() {
        check(CLProgramCache.sizeClass(20_000L * MB, 0L) == 0, "no limit: built");
        check(CLProgramCache.sizeClass(500L * MB, 500L * MB) == 0, "fixed limit: at the limit, built");
        check(CLProgramCache.sizeClass(500L * MB + 1, 500L * MB) == 2, "fixed limit: over it, CPU");
        check(CLProgramCache.sizeClass(900L * MB, 2_000L * MB) == 0, "fixed limit above 500 MB: built without a memory check");
        check(CLProgramCache.sizeClass(345L * MB, -1L) == 0, "by memory: up to 500 MB always built");
        check(CLProgramCache.sizeClass(500L * MB, -1L) == 0, "by memory: 500 MB always built");
        check(CLProgramCache.sizeClass(500L * MB + 1, -1L) == 1, "by memory: over 500 MB is a large build");
        check(CLProgramCache.sizeClass(11_700L * MB, -1L) == 1, "by memory: 11.7 GB is a large build");
    }

    private static void memoryRule() {
        long need = CompileMemory.compilerBytes(1_948L * MB); // a program the report in GitHub #39 had refused
        check(need == 1_948L * MB * CompileMemory.BYTES_PER_INLINED_CHAR, "need is the inlined size times the factor");
        check(CompileMemory.compilerBytes(Long.MAX_VALUE / 4) == Long.MAX_VALUE, "a huge size does not overflow");
        check(!CompileMemory.fits(need, -1L, 0L), "unknown free memory never fits");
        check(!CompileMemory.fits(need, 16 * GB, 0L), "1.9 GB inlined does not fit in 16 GB free");
        check(CompileMemory.fits(need, need + CompileMemory.RESERVE_BYTES, 0L), "exactly need + reserve fits");
        check(!CompileMemory.fits(need, need + CompileMemory.RESERVE_BYTES - 1, 0L), "one byte less does not");
        check(!CompileMemory.fits(need, need + CompileMemory.RESERVE_BYTES, 4 * GB), "unused heap is taken off");
        check(CompileMemory.fits(need, need + CompileMemory.RESERVE_BYTES + 4 * GB, 4 * GB), "unused heap added back fits");
        check(CompileMemory.fits(need, need + CompileMemory.RESERVE_BYTES, -5 * GB), "a negative heap figure counts as 0");
        check(CompileMemory.fits(0L, CompileMemory.RESERVE_BYTES, 0L), "nothing needed fits in the reserve alone");
    }

    private static void meminfo() {
        List<String> lines = List.of("MemTotal:       65700000 kB", "MemFree:         9000000 kB",
                "MemAvailable:   33554432 kB", "Buffers:          100000 kB");
        check(CompileMemory.memAvailable(lines) == 33554432L * 1024L, "MemAvailable in bytes");
        check(CompileMemory.memAvailable(List.of("MemTotal: 1 kB")) == -1L, "no MemAvailable line");
        check(CompileMemory.memAvailable(List.of("MemAvailable: lots kB")) == -1L, "an unreadable MemAvailable line");
    }

    private static void controlGroups() throws IOException {
        Path root = Files.createTempDirectory("superchunk-cgroup-test");
        try {
            // version 2: no limit on the leaf, 10 GB on its parent with 4 GB in use, 1 GB of it page cache
            group(root.resolve("a/b"), "memory.max", "max", "memory.current", String.valueOf(2 * GB));
            group(root.resolve("a"), "memory.max", String.valueOf(10 * GB), "memory.current", String.valueOf(4 * GB),
                    "memory.stat", "anon " + 3 * GB + "\nfile " + GB + "\nshmem " + GB / 4 + "\n");
            List<String> v2 = List.of("0::/a/b");
            check(CompileMemory.cgroupHeadroom(v2, root) == 10 * GB - 4 * GB + (GB - GB / 4),
                    "a parent's limit binds, and page cache that is not memory-backed counts as free");

            Files.writeString(root.resolve("a/b/memory.max"), String.valueOf(3 * GB));
            check(CompileMemory.cgroupHeadroom(v2, root) == GB, "the tighter of leaf and parent");

            Files.writeString(root.resolve("a/b/memory.max"), "max");
            Files.writeString(root.resolve("a/b/memory.high"), String.valueOf(5 * GB / 2));
            check(CompileMemory.cgroupHeadroom(v2, root) == GB / 2, "the soft limit counts as a limit");
            Files.delete(root.resolve("a/b/memory.high"));

            Files.writeString(root.resolve("a/memory.current"), String.valueOf(12 * GB));
            Files.writeString(root.resolve("a/memory.stat"), "file 0\nshmem 0\n");
            check(CompileMemory.cgroupHeadroom(v2, root) == 0L, "over the limit already: nothing, not a negative number");

            group(root.resolve("free/x"), "memory.max", "max", "memory.current", "123");
            check(CompileMemory.cgroupHeadroom(List.of("0::/free/x"), root) == Long.MAX_VALUE, "no limit anywhere");
            check(CompileMemory.cgroupHeadroom(List.of("0::/not/there"), root) == Long.MAX_VALUE, "a group that is not mounted");
            check(CompileMemory.cgroupHeadroom(List.of(), root) == Long.MAX_VALUE, "no control groups");
            check(CompileMemory.cgroupHeadroom(List.of("garbage"), root) == Long.MAX_VALUE, "an unreadable line");

            // a container sees its own group as the root of the mount
            Path container = root.resolve("container");
            group(container, "memory.max", String.valueOf(4 * GB), "memory.current", String.valueOf(GB));
            check(CompileMemory.cgroupHeadroom(List.of("0::/"), container) == 3 * GB, "a limit at the root of the mount");
            check(CompileMemory.cgroupHeadroom(List.of("0::/../../elsewhere"), container) == 3 * GB,
                    "a path leading out of the mount falls back to its root");

            // version 1: the memory controller's own tree, "no limit" as a number near 2^63
            Path v1 = root.resolve("v1");
            group(v1.resolve("memory/docker/x"), "memory.limit_in_bytes", String.valueOf(8 * GB),
                    "memory.usage_in_bytes", String.valueOf(7 * GB),
                    "memory.stat", "cache 1\ntotal_cache " + 2 * GB + "\ntotal_shmem " + GB + "\n");
            group(v1.resolve("memory/docker"), "memory.limit_in_bytes", "9223372036854771712",
                    "memory.usage_in_bytes", String.valueOf(7 * GB));
            List<String> one = List.of("12:cpu,cpuacct:/docker/x", "5:memory:/docker/x", "1:name=systemd:/docker/x");
            check(CompileMemory.cgroupHeadroom(one, v1) == 8 * GB - 7 * GB + GB, "version 1 limit, usage and cache");
            check(CompileMemory.cgroupHeadroom(List.of("5:cpu,memory:/docker"), v1) == Long.MAX_VALUE,
                    "version 1 writes no limit as a number near 2^63");

            // both at once (a hybrid mount): the tighter one
            group(v1.resolve("a"), "memory.max", String.valueOf(GB / 2), "memory.current", "0");
            check(CompileMemory.cgroupHeadroom(List.of("5:memory:/docker/x", "0::/a"), v1) == GB / 2, "hybrid: the tighter");
        } finally {
            try (var walk = Files.walk(root)) {
                walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** Where there is a {@code /proc/meminfo}, the real reading is a sane number. */
    private static void thisMachine() throws IOException {
        long available = CompileMemory.availableBytes();
        Path meminfo = Path.of("/proc/meminfo");
        if (Files.isReadable(meminfo)) {
            long total = -1L;
            for (String line : Files.readAllLines(meminfo)) {
                if (line.startsWith("MemTotal:")) {
                    total = Long.parseLong(line.trim().split("\\s+")[1]) * 1024L;
                }
            }
            check(available > 0L && available <= total, "available memory here is between 0 and the total: " + available);
        } else {
            check(available >= -1L, "available memory here: " + available);
        }
        check(CompileMemory.heapStillToFill() >= 0L, "heap still to fill is not negative");
        String returned = CompileMemory.returnFreedMemory(); // a JVM command that may not exist: never an exception
        check(returned == null || !returned.isEmpty(), "handing freed memory back reports something or nothing");
    }

    private static void group(Path dir, String... namesAndValues) throws IOException {
        Files.createDirectories(dir);
        for (int i = 0; i < namesAndValues.length; i += 2) {
            Files.writeString(dir.resolve(namesAndValues[i]), namesAndValues[i + 1] + "\n");
        }
    }

    private static void check(boolean ok, String what) {
        cases++;
        if (!ok) {
            throw new AssertionError(what);
        }
    }
}
