package dev.superchunk.com.ishland.c2me.fixes.worldgen.threading_issues.mixin.threading;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import net.minecraft.core.BlockPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.feature.stateproviders.RandomizedIntStateProvider;
import org.spongepowered.asm.mixin.Mixin;

/**
 * {@code RandomizedIntStateProvider.getState} keeps the property it found last in a field and reads
 * that field again after checking it. Worldgen threads share one provider per configured feature,
 * so another thread can swap the field between the check and the use, and {@code setValue} then
 * throws for a block that does not have that property.
 *
 * <p>Upstream C2ME (ishland) replaces the method with a copy that reads the field once. SuperChunk
 * runs the game's own method under the provider's lock instead (2026-11-26): the same fix, and
 * another mod's hook in the method still applies and runs. The method is called a few dozen times
 * per chunk (cave vines, mangrove propagules), so the lock is never contended for long.
 */
@Mixin(RandomizedIntStateProvider.class)
public abstract class MixinRandomizedIntBlockStateProvider {

    @WrapMethod(method = "getState")
    private BlockState superchunk$oneThreadAtATime(RandomSource random, BlockPos pos, Operation<BlockState> original) {
        synchronized (this) {
            return original.call(random, pos);
        }
    }

}
