package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.mixin.async_serialization;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.AsyncSerializationManager;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.async_chunkio.ChunkIoMainThreadTaskUtils;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.storage.ChunkSerializer;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

/**
 * Forge 1.20.1 (plan §1.2 row 16, RENAMED descriptor): {@code getBlockEntityNbtForSaving}
 * takes only {@code BlockPos} on 1.20.1 (src1201 ChunkAccess:299 — no registry param) —
 * the write redirect target + handler drop the HolderLookup.Provider arg.
 */
@Mixin(ChunkSerializer.class)
public class MixinChunkSerializer {

    @Shadow @Final private static Logger LOGGER;

    // SuperChunk (2026-11-26): @WrapOperation where upstream has @Redirect, so that another mod's
    // @Redirect or @ModifyArg on the same call still applies (two redirects cannot share a call).
    @WrapOperation(method = "read", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/ai/village/poi/PoiManager;checkConsistencyWithBlocks(Lnet/minecraft/core/SectionPos;Lnet/minecraft/world/level/chunk/LevelChunkSection;)V"), require = 0)
    private static void onPoiStorageInitForPalette(PoiManager instance, SectionPos sectionPos, LevelChunkSection chunkSection, Operation<Void> original) {
        ChunkIoMainThreadTaskUtils.executeMain(() -> original.call(instance, sectionPos, chunkSection));
    }

    @WrapOperation(method = "write", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;getBlockEntitiesPos()Ljava/util/Set;"), require = 0)
    private static Set<BlockPos> onChunkGetBlockEntityPositions(ChunkAccess chunk, Operation<Set<BlockPos>> original) {
        final AsyncSerializationManager.Scope scope = AsyncSerializationManager.getScope(chunk.getPos());
        return scope != null ? scope.blockEntities.keySet() : original.call(chunk);
    }

    @WrapOperation(method = "write", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/chunk/ChunkAccess;getBlockEntityNbtForSaving(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/nbt/CompoundTag;"), require = 0)
    private static CompoundTag onChunkGetPackedBlockEntityNbt(ChunkAccess chunk, BlockPos pos, Operation<CompoundTag> original) {
        final AsyncSerializationManager.Scope scope = AsyncSerializationManager.getScope(chunk.getPos());
        if (scope == null) return original.call(chunk, pos);
        return scope.blockEntities.get(pos);
    }

}
