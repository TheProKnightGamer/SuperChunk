package dev.superchunk.com.ishland.vmp.mixins.playerwatching;

import com.google.common.collect.ImmutableList;
import dev.superchunk.com.ishland.vmp.common.chunkwatching.AreaPlayerChunkWatchingManager;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.List;

/**
 * {@code ChunkMap.getPlayers} without a walk over every player in the level, from VMP's
 * area-based player watching.
 *
 * <p><b>What is left of it.</b> Upstream VMP replaces chunk tracking as a set: it turns the game's
 * {@code applyChunkTrackingView} into a no-op, sends and drops chunks from the listeners of a
 * square area map, and overwrites {@code ChunkTrackingView.isWithinDistance} with a Chebyshev test
 * so the rest of the game agrees with the square. That last overwrite is on a class the client's
 * renderer uses too. The result was a server that sent every player 4,489 chunks at view distance
 * 32 where the game sends 3,653, and a client (with this mod installed) that built and drew
 * 65 x 65 chunk columns where the game draws 3,461.
 *
 * <p>Those three pieces are gone. The game's own code tracks, sends and drops chunks again, in its
 * own shape, including on a view-distance change (its {@code tick()} re-checks every player). What
 * stays is the index: each player is filed under the chunks of the square around their view, kept
 * in step from the one method that changes a view, and {@link #getPlayers} asks only the players
 * filed under the chunk, with the game's own two tests.
 *
 * <p>Nothing else reads the index and no other class depends on this mixin, so it could be left
 * out when another mod hooks {@code getPlayers}. {@code OverwriteStandDown} keeps it for now; the
 * reason is next to its entry there.
 *
 * <p>{@code -Dsuperchunk.vmp.verifyTrackedPlayers=true} checks every answer against the game's
 * walk over all players and warns on a difference.
 */
@Mixin(ChunkMap.class)
public abstract class MixinThreadedAnvilChunkStorage {

    @Unique
    private static final boolean vmp$VERIFY = Boolean.getBoolean("superchunk.vmp.verifyTrackedPlayers");

    @Unique
    private static final Logger vmp$LOGGER = LoggerFactory.getLogger("SuperChunk-PlayerIndex");

    @Unique
    private static int vmp$mismatches;

    @Shadow @Final public ServerLevel level;

    @Shadow @Final private PlayerMap playerMap;

    @Shadow
    abstract boolean isChunkTracked(ServerPlayer player, int x, int z);

    @Shadow
    private boolean isChunkOnTrackedBorder(ServerPlayer player, int x, int z) {
        throw new AbstractMethodError();
    }

    @Unique
    private final AreaPlayerChunkWatchingManager vmp$index = new AreaPlayerChunkWatchingManager();

    /**
     * Keeps the index in step with the view. Every change of a player's view for this level goes
     * through {@code applyChunkTrackingView}: joining, moving, either side changing the view
     * distance, and leaving. The game leaves the view alone when the player is already in another
     * level, and so does this.
     */
    @Inject(method = "applyChunkTrackingView", at = @At("TAIL"))
    private void vmp$fileView(ServerPlayer player, ChunkTrackingView applied, CallbackInfo ci) {
        if (player.level() != this.level) {
            return;
        }
        if (player.getChunkTrackingView() instanceof ChunkTrackingView.Positioned view) {
            // The view reaches viewDistance + 1 chunks from its centre (Positioned.minX .. maxX).
            this.vmp$index.put(player, view.center().x, view.center().z, view.viewDistance() + 1);
        } else {
            this.vmp$index.remove(player);
        }
    }

    /** A player who has left this level is out of the index whatever happened to their view. */
    @Inject(method = "updatePlayerStatus", at = @At("RETURN"))
    private void vmp$forgetRemoved(ServerPlayer player, boolean track, CallbackInfo ci) {
        if (!track) {
            this.vmp$index.remove(player);
        }
    }

    /**
     * @author ishland (the lookup), SuperChunk (the game's own test on each candidate)
     * @reason ask the players whose view can cover the chunk, not every player in the level
     */
    @Overwrite
    public List<ServerPlayer> getPlayers(ChunkPos pos, boolean boundaryOnly) {
        final Object[] candidates = this.vmp$index.getPlayersWatchingChunkArray(pos.toLong());
        final ImmutableList.Builder<ServerPlayer> builder = ImmutableList.builder();

        for (Object candidate : candidates) {
            if (candidate instanceof ServerPlayer player
                    && (boundaryOnly
                            ? this.isChunkOnTrackedBorder(player, pos.x, pos.z)
                            : this.isChunkTracked(player, pos.x, pos.z))) {
                builder.add(player);
            }
        }

        final List<ServerPlayer> found = builder.build();
        if (vmp$VERIFY) {
            this.vmp$verify(pos, boundaryOnly, found);
        }
        return found;
    }

    @Unique
    private void vmp$verify(ChunkPos pos, boolean boundaryOnly, List<ServerPlayer> found) {
        int expected = 0;
        boolean same = true;
        for (ServerPlayer player : this.playerMap.getAllPlayers()) {
            if (boundaryOnly ? this.isChunkOnTrackedBorder(player, pos.x, pos.z) : this.isChunkTracked(player, pos.x, pos.z)) {
                expected++;
                boolean present = false;
                for (ServerPlayer other : found) {
                    present |= other == player;
                }
                same &= present;
            }
        }
        if ((!same || expected != found.size()) && vmp$mismatches++ < 20) {
            vmp$LOGGER.warn("[player-index] chunk {} boundaryOnly={}: index answered {} players, the game's walk {} ({} filed in {})",
                    pos, boundaryOnly, found.size(), expected, this.vmp$index.size(), this.level.dimension().location());
        }
    }

}
