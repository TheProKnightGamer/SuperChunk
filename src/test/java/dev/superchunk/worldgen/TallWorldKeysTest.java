package dev.superchunk.worldgen;

import dev.superchunk.com.ishland.c2me.opts.worldgen.vanilla.aquifer.ScAquiferCellCache;
import java.io.InputStream;
import java.util.List;
import java.util.Random;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.tree.AnnotationNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.MethodNode;

/**
 * Worlds taller than a datapack can make them (on NeoForge 1.21.1, Better Cubic Chunks: 32,768 or 1,048,576 blocks,
 * GitHub #42). Three places assumed vanilla's limits:
 * <ul>
 *   <li>the aquifer cell key gave the cell's Y 11 bits, so cells 24,576 blocks apart shared a key;</li>
 *   <li>the aquifer clamped positions to the Y range {@code BlockPos} packs in vanilla, where such a
 *       mod repacks it ({@link BlockPosRange} reads the range from the running game);</li>
 *   <li>{@code ChunkAccess} answered its cached heights from the end of its constructor on, and a
 *       mod's constructor hook that ran first read 0.</li>
 * </ul>
 */
public final class TallWorldKeysTest {

    public static void main(String[] args) throws Exception {
        cellKeysAreExact();
        packingRangeIsVanillaHere();
        heightsAreCapturedAtTheStore();
        System.out.println("TallWorldKeysTest: PASS (" + checked + " cell keys)");
    }

    private static long checked;

    /** Every field of a key reads back, so two different cells never share one. */
    private static void cellKeysAreExact() {
        int[] xz = {-(1 << 21), -(1 << 21) + 1, -1_875_000, -1, 0, 1, 1_875_000, (1 << 21) - 1};
        int[] ys = {-(1 << 18), -43_691, -2_731, -1_367, -1_025, -1_024, -1, 0, 1, 1_023, 1_024, 1_366, 2_730, 43_690, (1 << 18) - 1};
        for (int l : xz) {
            for (int n : xz) {
                for (int m : ys) {
                    check(l, m, n);
                }
            }
        }
        Random random = new Random(0xC0B1CL);
        for (int i = 0; i < 2_000_000; i++) {
            check(random.nextInt(1 << 22) - (1 << 21), random.nextInt(1 << 19) - (1 << 18), random.nextInt(1 << 22) - (1 << 21));
        }
        // The pair the 11-bit layout confused: one grid row and the row 2048 above it.
        require(ScAquiferCellCache.packCell(3, -948, 7, false) != ScAquiferCellCache.packCell(3, 1100, 7, false),
                "cells 2048 rows apart share a key");
    }

    private static void check(int l, int m, int n) {
        for (int flat = 0; flat < 2; flat++) {
            long key = ScAquiferCellCache.packCell(l, m, n, flat == 1);
            int rl = (int) (key >> 42);
            int rn = (int) (key << 22 >> 42);
            int rm = (int) (key << 44 >> 45);
            require(rl == l && rm == m && rn == n && (key & 1L) == flat,
                    "cell (" + l + ", " + m + ", " + n + ", " + flat + ") read back as (" + rl + ", " + rm + ", " + rn + ", " + (key & 1L) + ")");
            checked++;
        }
    }

    /** Without a repacking mod the range is the 12 signed bits vanilla gives Y. */
    private static void packingRangeIsVanillaHere() {
        require(BlockPosRange.MIN_Y == -2048 && BlockPosRange.MAX_Y == 2047,
                "BlockPos Y range read as " + BlockPosRange.MIN_Y + ".." + BlockPosRange.MAX_Y);
    }

    /** The cached heights are set where the constructor stores the accessor, not when it returns. */
    private static void heightsAreCapturedAtTheStore() throws Exception {
        ClassNode node = new ClassNode();
        try (InputStream in = TallWorldKeysTest.class.getResourceAsStream("/dev/superchunk/mixin/MixinChunkAccessInlineHeights.class")) {
            require(in != null, "MixinChunkAccessInlineHeights.class not found");
            new ClassReader(in).accept(node, ClassReader.SKIP_CODE);
        }
        for (MethodNode method : node.methods) {
            if (!method.name.equals("superchunk$initHeights")) {
                continue;
            }
            List<AnnotationNode> annotations = method.visibleAnnotations;
            require(annotations != null && !annotations.isEmpty(), "superchunk$initHeights has no injector");
            String text = describe(annotations.get(0));
            // Forge: on the constructor's first use of the accessor, the statement after the store
            // (Mixin 0.8.5 allows no @Inject inside a constructor but at RETURN).
            require(text.contains("<init>") && text.contains("ModifyExpressionValue") && text.contains("getSectionsCount")
                            && text.contains("ordinal 0") && !text.contains("RETURN"),
                    "superchunk$initHeights does not run on the constructor's first use of the accessor: " + text);
            return;
        }
        throw new AssertionError("superchunk$initHeights not found");
    }

    private static String describe(Object value) {
        if (value instanceof AnnotationNode annotation) {
            StringBuilder sb = new StringBuilder(annotation.desc).append('{');
            if (annotation.values != null) {
                for (Object v : annotation.values) {
                    sb.append(describe(v)).append(' ');
                }
            }
            return sb.append('}').toString();
        }
        if (value instanceof List<?> list) {
            StringBuilder sb = new StringBuilder("[");
            for (Object v : list) {
                sb.append(describe(v)).append(' ');
            }
            return sb.append(']').toString();
        }
        if (value instanceof String[] pair) {
            return pair[1];
        }
        return String.valueOf(value);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }
}
