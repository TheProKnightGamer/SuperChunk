package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.superchunk.com.ishland.c2me.base.common.util.InvokingExecutorService;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.ExecutorService;

@Mixin(NoiseBasedChunkGenerator.class)
public class MixinNoiseChunkGenerator {

    // SuperChunk (2026-11-26): @WrapOperation where upstream has @Redirect, so that another mod's
    // @Redirect or @ModifyArg on the same call still applies (two redirects cannot share a call).
    @WrapOperation(method = "fillFromNoise", at = @At(value = "INVOKE", target = "Lnet/minecraft/Util;backgroundExecutor()Ljava/util/concurrent/ExecutorService;"), require = 0)
    private ExecutorService redirectPopulateNoiseExecutor(Operation<ExecutorService> original) {
        return InvokingExecutorService.INSTANCE;
    }

    @WrapOperation(method = "createBiomes", at = @At(value = "INVOKE", target = "Lnet/minecraft/Util;backgroundExecutor()Ljava/util/concurrent/ExecutorService;"), require = 0)
    private ExecutorService redirectBiomeExecutor(Operation<ExecutorService> original) {
        return InvokingExecutorService.INSTANCE;
    }

}
