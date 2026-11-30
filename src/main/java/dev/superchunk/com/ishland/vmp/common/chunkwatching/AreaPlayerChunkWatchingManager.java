package dev.superchunk.com.ishland.vmp.common.chunkwatching;

import dev.superchunk.com.ishland.vmp.common.maps.AreaMap;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.server.level.ServerPlayer;

/**
 * Which players can be tracking a chunk: the lookup behind {@code ChunkMap.getPlayers}.
 *
 * <p>From VMP's {@code AreaPlayerChunkWatchingManager}. Upstream also decided from this map which
 * chunks a player is sent, and the map is a square, so every player tracked a square of view
 * distance + 1 around them: 4,489 chunks at view distance 32 where the game tracks 3,653. The
 * 836 extra chunks sit in the corners, past what a client draws.
 *
 * <p>Since 2026-11-28 the game's own tracking view decides what is sent and dropped again, and
 * this class is only an index. A player is filed under every chunk of the square around their
 * view; the caller applies the game's own test to each candidate. The square has to cover the
 * view, never match it.
 */
public class AreaPlayerChunkWatchingManager {

    private final AreaMap<ServerPlayer> playerAreaMap = new AreaMap<>();
    private final ReferenceOpenHashSet<ServerPlayer> members = new ReferenceOpenHashSet<>();

    /** Files the player under the square of {@code radius} chunks around the chunk, replacing an earlier entry. */
    public void put(ServerPlayer player, int chunkX, int chunkZ, int radius) {
        if (this.members.add(player)) {
            this.playerAreaMap.add(player, chunkX, chunkZ, radius);
        } else {
            this.playerAreaMap.update(player, chunkX, chunkZ, radius);
        }
    }

    public void remove(ServerPlayer player) {
        if (this.members.remove(player)) {
            this.playerAreaMap.remove(player);
        }
    }

    /** The players filed under the chunk, in a raw array with empty slots; do not keep or change it. */
    public Object[] getPlayersWatchingChunkArray(long coordinateKey) {
        return this.playerAreaMap.getObjectsInRangeArray(coordinateKey);
    }

    public int size() {
        return this.members.size();
    }
}
