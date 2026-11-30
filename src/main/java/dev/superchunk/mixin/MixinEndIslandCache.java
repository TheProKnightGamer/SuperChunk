package dev.superchunk.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.superchunk.worldgen.EndIslandCache;
import dev.superchunk.worldgen.ForeignHooks;
import net.minecraft.world.level.levelgen.synth.SimplexNoise;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * The End's island height: {@link EndIslandCache#height} answers {@code getHeightValue} from the
 * islands it remembers per chunk coordinate, instead of testing 625 coordinates with simplex noise
 * on every call.
 *
 * <p>A wrap, so the game's method stays in place: it runs whenever another mod hooks it or
 * {@code SimplexNoise.getValue} ({@link ForeignHooks}), with the switch off, and in verify mode,
 * where both run and the float bits are compared.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$EndIslandDensityFunction")
public abstract class MixinEndIslandCache {

    @Unique
    private static byte superchunk$islandHooks;

    @WrapMethod(method = "getHeightValue", require = 0)
    private static float superchunk$rememberedIslands(SimplexNoise noise, int x, int z, Operation<Float> original) {
        if (!EndIslandCache.ENABLED) {
            return original.call(noise, x, z);
        }
        byte state = superchunk$islandHooks;
        if (state == ForeignHooks.UNKNOWN) {
            state = ForeignHooks.state("The End island height copy (EndIslandDensityFunction.getHeightValue)",
                    "net.minecraft.world.level.levelgen.DensityFunctions$EndIslandDensityFunction#getHeightValue",
                    "net.minecraft.world.level.levelgen.synth.SimplexNoise#getValue");
            superchunk$islandHooks = state;
        }
        if (state != ForeignHooks.CLEAR) {
            return original.call(noise, x, z);
        }
        float height = EndIslandCache.of(noise).height(noise, x, z);
        if (EndIslandCache.VERIFY) {
            float vanilla = original.call(noise, x, z);
            EndIslandCache.recordVerify(x, z, height, vanilla);
            return vanilla;
        }
        return height;
    }
}
