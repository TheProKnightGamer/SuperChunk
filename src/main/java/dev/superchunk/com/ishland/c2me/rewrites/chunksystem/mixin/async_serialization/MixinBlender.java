package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.mixin.async_serialization;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.ProtoChunkExtension;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(Blender.class)
public class MixinBlender {

    // SuperChunk (2026-11-26): @WrapOperation where upstream has @Redirect, so that another mod's
    // @Redirect or @ModifyArg on the same call still applies (two redirects cannot share a call).
    @WrapOperation(method = "of", at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/WorldGenRegion;isOldChunkAround(Lnet/minecraft/world/level/ChunkPos;I)Z"), require = 0)
    private static boolean redirectNeedsBlending(WorldGenRegion instance, ChunkPos chunkPos, int checkRadius, Operation<Boolean> original) {
        return ((ProtoChunkExtension) instance.getChunk(chunkPos.x, chunkPos.z)).getNeedBlending();
    }

}
