package dev.superchunk.worldgen;

import net.minecraft.core.BlockPos;

/**
 * The block heights {@link BlockPos#asLong(int, int, int)} can hold, read from the running game.
 *
 * <p>Vanilla packs Y into 12 signed bits (-2048..2047). A mod that raises the world height has to
 * widen that (on NeoForge 1.21.1 Better Cubic Chunks repacks to 16 or 20 bits, GitHub #42), and code here that guards
 * against the packing limit must then use the widened one: {@code BlockPos.PACKED_Y_LENGTH} is a
 * compile-time constant, so reading the field would give the 12 this was compiled against. The
 * range is found by packing and unpacking heights with the game's own methods instead.
 */
public final class BlockPosRange {

    /** Lowest and highest Y that survive {@code BlockPos.getY(BlockPos.asLong(0, y, 0))}. */
    public static final int MIN_Y;
    public static final int MAX_Y;

    static {
        int bits = 12;
        try {
            while (bits < 31 && holds(bits + 1)) {
                bits++;
            }
            if (!holds(bits)) {
                bits = 12;
            }
        } catch (Throwable t) {
            bits = 12;
        }
        MIN_Y = -(1 << (bits - 1));
        MAX_Y = (1 << (bits - 1)) - 1;
    }

    private BlockPosRange() {
    }

    /** Whether a signed field of {@code bits} bits fits: its two end values come back unchanged. */
    private static boolean holds(int bits) {
        int lo = -(1 << (bits - 1));
        int hi = (1 << (bits - 1)) - 1;
        return BlockPos.getY(BlockPos.asLong(0, lo, 0)) == lo && BlockPos.getY(BlockPos.asLong(0, hi, 0)) == hi
                && BlockPos.getX(BlockPos.asLong(1, hi, -1)) == 1 && BlockPos.getZ(BlockPos.asLong(1, lo, -1)) == -1;
    }
}
