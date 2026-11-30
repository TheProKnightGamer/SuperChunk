package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.superchunk.com.ishland.c2me.base.common.util.InvokingExecutorService;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.concurrent.ExecutorService;

@Mixin(ChunkGenerator.class)
public class MixinChunkGenerator {

    // SuperChunk (2026-11-26): @WrapOperation where upstream has @Redirect, so that another mod's
    // @Redirect or @ModifyArg on the same call still applies (two redirects cannot share a call).
    @WrapOperation(method = "createBiomes", at = @At(value = "INVOKE", target = "Lnet/minecraft/Util;backgroundExecutor()Ljava/util/concurrent/ExecutorService;"), require = 0)
    private ExecutorService redirectBiomeExecutor(Operation<ExecutorService> original) {
        return InvokingExecutorService.INSTANCE;
    }

}
