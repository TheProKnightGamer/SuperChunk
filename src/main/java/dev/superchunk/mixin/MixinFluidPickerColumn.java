package dev.superchunk.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.superchunk.worldgen.ColumnFluidPicker;
import dev.superchunk.worldgen.ForeignHooks;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Marks the generator's global fluid picker as depending on height only ({@link ColumnFluidPicker}),
 * which is what lets the cell shortcuts of the noise fill work in dimensions without noise aquifers.
 * The picker itself is the game's, called for every answer. Not wrapped while another mod hooks
 * {@code createFluidPicker} (its picker may read x and z).
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class MixinFluidPickerColumn {

    @Unique
    private static final boolean SUPERCHUNK$COLUMN_PICKER =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.disabledAquiferCells", "true"));

    @WrapMethod(method = "createFluidPicker", require = 0)
    private static Aquifer.FluidPicker superchunk$markColumnPicker(NoiseGeneratorSettings settings,
                                                                  Operation<Aquifer.FluidPicker> original) {
        Aquifer.FluidPicker picker = original.call(settings);
        if (SUPERCHUNK$COLUMN_PICKER && picker != null && !(picker instanceof ColumnFluidPicker)
                && ForeignHooks.state("The height-only fluid picker (NoiseBasedChunkGenerator.createFluidPicker)",
                "net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator#createFluidPicker") == ForeignHooks.CLEAR) {
            return new ColumnFluidPicker(picker);
        }
        return picker;
    }
}
