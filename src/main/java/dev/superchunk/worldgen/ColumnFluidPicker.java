package dev.superchunk.worldgen;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Aquifer;

/**
 * The game's own global fluid picker ({@code NoiseBasedChunkGenerator.createFluidPicker}), marked
 * as depending on y only.
 *
 * <p>Vanilla's picker is {@code (x, y, z) -> y < Math.min(-54, seaLevel) ? lava : sea}: it never
 * reads x or z. A dimension without noise aquifers (the Nether, the End, a datapack's) decides
 * every non-solid block with it alone ({@code Aquifer.createDisabled}:
 * {@code picker.computeFluid(x, y, z).at(y)}), so whether a block of such a dimension is air
 * depends on its height only. This wrapper keeps that fact attached to the picker object: every
 * call still goes to the game's picker, and {@link #airAt} remembers, per height, whether its
 * answer there is {@code Blocks.AIR}.
 *
 * <p>Made only while nothing else hooks {@code createFluidPicker} ({@code MixinFluidPickerColumn});
 * a picker from anywhere else is not wrapped and nothing is assumed about it.
 */
public final class ColumnFluidPicker implements Aquifer.FluidPicker {

    private static final int OFFSET = 2048;
    private static final byte AIR = 1;
    private static final byte NOT_AIR = 2;

    private final Aquifer.FluidPicker picker;
    /** Per height (index y + 2048): 0 not asked yet. Racing threads store the same answer. */
    private final byte[] air = new byte[2 * OFFSET];

    public ColumnFluidPicker(Aquifer.FluidPicker picker) {
        this.picker = picker;
    }

    @Override
    public Aquifer.FluidStatus computeFluid(int x, int y, int z) {
        return this.picker.computeFluid(x, y, z);
    }

    /** Whether the disabled aquifer answers {@code Blocks.AIR.defaultBlockState()} for a non-solid block at this height. */
    public boolean airAt(int y) {
        int index = y + OFFSET;
        if (index < 0 || index >= this.air.length) {
            return this.picker.computeFluid(0, y, 0).at(y) == Blocks.AIR.defaultBlockState();
        }
        byte known = this.air[index];
        if (known == 0) {
            known = this.picker.computeFluid(0, y, 0).at(y) == Blocks.AIR.defaultBlockState() ? AIR : NOT_AIR;
            this.air[index] = known;
        }
        return known == AIR;
    }

    /** {@link #airAt} for every height of {@code [y0, y0 + h)}. */
    public boolean airFrom(int y0, int h) {
        for (int y = y0; y < y0 + h; y++) {
            if (!this.airAt(y)) {
                return false;
            }
        }
        return true;
    }
}
