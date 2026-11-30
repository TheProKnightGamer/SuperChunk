package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.mixin.fluid_postprocessing;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(LevelChunk.class)
public class MixinWorldChunk {

    // SuperChunk (2026-11-26): @WrapOperation where upstream has @Redirect, so that another mod's
    // @Redirect or @ModifyArg on the same call still applies (two redirects cannot share a call).
    @WrapOperation(method = "postProcessGeneration", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/material/FluidState;tick(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)V"))
    private void redirectFluidScheduledTick(FluidState instance, Level world, BlockPos pos, Operation<Void> original) {
        world.scheduleTick(pos, instance.getType(), 1);
    }

}
