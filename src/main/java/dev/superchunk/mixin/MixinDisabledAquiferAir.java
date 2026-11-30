package dev.superchunk.mixin;

import dev.superchunk.worldgen.AirCells;
import dev.superchunk.worldgen.ColumnFluidPicker;
import net.minecraft.world.level.levelgen.Aquifer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * The air test of the noise fill's cell shortcuts ({@link AirCells.AirPredicate}) for the aquifer of
 * dimensions without noise aquifers: {@code Aquifer.createDisabled}'s anonymous class, used by the
 * Nether, the End and any datapack dimension with {@code aquifers_enabled: false}.
 *
 * <p>That aquifer answers a non-solid block with {@code picker.computeFluid(x, y, z).at(y)}. With
 * the game's own picker, which reads the height only ({@link ColumnFluidPicker}), a cell is all air
 * exactly when each of its heights is. With any other picker nothing is known and the answer is no,
 * so the cell's blocks are decided one by one as before.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.Aquifer$1")
public abstract class MixinDisabledAquiferAir implements AirCells.AirPredicate {

    @Shadow(aliases = {"val$fluidRule", "f_188388_"})
    @Final
    Aquifer.FluidPicker val$fluidRule;

    @Override
    public boolean superchunk$airCell(int x0, int y0, int z0, int w, int h) {
        return this.val$fluidRule instanceof ColumnFluidPicker picker && picker.airFrom(y0, h);
    }
}
