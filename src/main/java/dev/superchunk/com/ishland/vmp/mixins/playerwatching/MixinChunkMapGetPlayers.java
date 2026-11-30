package dev.superchunk.com.ishland.vmp.mixins.playerwatching;

import com.google.common.collect.ImmutableList;
import dev.superchunk.com.ishland.vmp.common.chunkwatching.AreaPlayerChunkWatchingManager;
import dev.superchunk.com.ishland.vmp.common.playerwatching.TACSExtension;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;

import java.util.List;

/**
 * VMP's {@code getPlayers} overwrite, split out of {@link MixinThreadedAnvilChunkStorage} to run below the default
 * mixin priority. Mixin refuses any injector other than HEAD/RETURN/TAIL into a method overwritten by a mixin of the
 * same or higher priority, and fails the whole class. At VMP's 1050, CBC: Modern Warfare's (and SecurityCraft's)
 * camera mixin, a {@code @ModifyExpressionValue} on {@code getLastSectionPos()} here, crashed the server on the first
 * load of {@code ChunkMap}. At 900 it applies to this body, whose {@code getLastSectionPos()} call it can find, as it
 * does to vanilla's, so the distance check uses the player's camera while they look through it.
 *
 * <p>The test on each candidate is the player's view as {@code AreaPlayerChunkWatchingManager} keeps it: the game's
 * own shape at the server's view distance, inside the square the client can show. Until 2026-11-28 it was a square.
 */
@Mixin(value = ChunkMap.class, priority = 900)
public abstract class MixinChunkMapGetPlayers {

    /**
     * @author ishland (the lookup), SuperChunk (the shape)
     * @reason ask the players filed under the chunk, not every player in the level
     */
    @Overwrite
    public List<ServerPlayer> getPlayers(ChunkPos chunkPos, boolean onlyOnWatchDistanceEdge) {
        // NOTE: no chunkSender.isPending clause — the API is 1.20.2+; 1.20.1 has no pending set.
        final AreaPlayerChunkWatchingManager watching = ((TACSExtension) this).getAreaPlayerChunkWatchingManager();
        final Object[] set = watching.getPlayersWatchingChunkArray(chunkPos.toLong());
        final ImmutableList.Builder<ServerPlayer> builder = ImmutableList.builder();
        for (Object __player : set) {
            if (__player instanceof ServerPlayer serverPlayer) {
                // The centre is read here, as the game's own body reads it: other mods replace this call.
                final SectionPos watched = serverPlayer.getLastSectionPos();
                if (onlyOnWatchDistanceEdge
                        ? watching.onViewBorder(serverPlayer, watched.x(), watched.z(), chunkPos.x, chunkPos.z)
                        : watching.inView(serverPlayer, watched.x(), watched.z(), chunkPos.x, chunkPos.z)) {
                    builder.add(serverPlayer);
                }
            }
        }
        return builder.build();
    }
}
