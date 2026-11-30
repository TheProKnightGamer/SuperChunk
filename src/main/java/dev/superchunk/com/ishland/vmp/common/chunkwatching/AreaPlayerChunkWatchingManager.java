package dev.superchunk.com.ishland.vmp.common.chunkwatching;

import dev.superchunk.com.ishland.vmp.common.maps.AreaMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;

/**
 * Which chunks each player is sent, from VMP's {@code AreaPlayerChunkWatchingManager}, re-based
 * for Forge 1.20.1 (no {@code ChunkTrackingView} before 1.20.2; see
 * portplans/vmp-notickvd-player.md §2.1).
 *
 * <p><b>The shape (changed 2026-11-28).</b> Upstream sends every player a square, and this port
 * did too: (2 x view distance + 1) squared chunks, 4,225 at view distance 32, where the game
 * sends 3,653. A player's view is now what the game sends, {@code ChunkMap.isChunkInRange} at the
 * server's view distance, cut down to the square the client can show when the client asked for
 * less. A 1.20.1 client draws the whole square of its render distance, so a client with a short
 * render distance keeps its corners, as it does on a server without this mod; a client at or
 * above the server's view distance gets exactly the game's set.
 *
 * <p>The area map no longer decides anything. It is the index behind {@code ChunkMap.getPlayers}:
 * a player is filed under every chunk of the square around their view, and
 * {@link #inView(ServerPlayer, int, int, int, int)} is the test for each candidate. What is sent
 * and dropped is the difference between a player's old and new view, worked out here on each of
 * the five events (join, leave, move, client view distance, server view distance) and passed to
 * the two listeners, nearest chunk first.
 *
 * <p>The per-player view distance is the {@link PlayerClientVDTracking} duck (1.20.1 has no
 * {@code requestedViewDistance()}).
 *
 * <p>KNOWN GAP (carried over from neo, doc corrected 2026-07-02): the general-player area map
 * (VMP's spawn-proximity overwrites) is dropped; {@code anyPlayerCloseEnoughForSpawning} /
 * {@code getPlayersCloseForSpawning} stay vanilla O(players). Only watching/sending is ported.
 */
public class AreaPlayerChunkWatchingManager {

    /** A player's view: centre chunk, the client's square (render distance + 1), the server's view distance. */
    private record View(int x, int z, int clientRadius, int serverDistance) {

        boolean contains(int chunkX, int chunkZ) {
            return covers(this.x, this.z, chunkX, chunkZ);
        }

        /** The same shape around another centre: {@code getPlayers} supplies the centre it was given. */
        boolean covers(int centerX, int centerZ, int chunkX, int chunkZ) {
            return Math.max(Math.abs(chunkX - centerX), Math.abs(chunkZ - centerZ)) <= this.clientRadius
                    && ChunkMap.isChunkInRange(chunkX, chunkZ, centerX, centerZ, this.serverDistance);
        }

        /** No chunk further than this from the centre, on either axis, is in the view. */
        int reach() {
            return Math.min(this.clientRadius, this.serverDistance + 1);
        }
    }

    private final AreaMap<ServerPlayer> playerAreaMap = new AreaMap<>();
    private final Reference2ObjectOpenHashMap<ServerPlayer, View> views = new Reference2ObjectOpenHashMap<>();
    private final Listener addListener;
    private final Listener removeListener;

    private int watchDistance = 5;

    public AreaPlayerChunkWatchingManager() {
        this(null, null, null);
    }

    public AreaPlayerChunkWatchingManager(Listener addListener, Listener removeListener, ChunkMap tacs) {
        this.addListener = addListener;
        this.removeListener = removeListener;
    }

    public void tick() {
        for (Reference2ObjectMap.Entry<ServerPlayer, View> entry : this.views.reference2ObjectEntrySet()) {
            final ServerPlayer player = entry.getKey();
            final PlayerClientVDTracking vdTracking = (PlayerClientVDTracking) player;
            if (vdTracking.isClientViewDistanceChanged()) {
                vdTracking.getClientViewDistance(); // consume the changed flag (neo parity)
                final View old = entry.getValue();
                entry.setValue(this.change(player, old, this.viewAt(player, old.x, old.z)));
            }
        }
    }

    public void setWatchDistance(int watchDistance) {
        this.watchDistance = Math.max(2, watchDistance);
        for (Reference2ObjectMap.Entry<ServerPlayer, View> entry : this.views.reference2ObjectEntrySet()) {
            final View old = entry.getValue();
            entry.setValue(this.change(entry.getKey(), old, this.viewAt(entry.getKey(), old.x, old.z)));
        }
    }

    public int getWatchDistance() {
        return watchDistance;
    }

    /** The players filed under the chunk, in a raw array with empty slots; apply {@link #inView} to each. */
    public Object[] getPlayersWatchingChunkArray(long coordinateKey) {
        return this.playerAreaMap.getObjectsInRangeArray(coordinateKey);
    }

    /**
     * Whether the chunk is in the player's view, taken around the given centre. The centre is the
     * caller's because {@code getPlayers} reads it from {@code getLastSectionPos()}, a call other
     * mods replace (a camera the player is looking through).
     */
    public boolean inView(ServerPlayer player, int centerX, int centerZ, int chunkX, int chunkZ) {
        final View view = this.views.get(player);
        return view != null && view.covers(centerX, centerZ, chunkX, chunkZ);
    }

    /** In the view with a diagonal neighbour outside it: the game's {@code isChunkOnRangeBorder}, for this shape. */
    public boolean onViewBorder(ServerPlayer player, int centerX, int centerZ, int chunkX, int chunkZ) {
        final View view = this.views.get(player);
        return view != null && view.covers(centerX, centerZ, chunkX, chunkZ)
                && (!view.covers(centerX, centerZ, chunkX + 1, chunkZ + 1) || !view.covers(centerX, centerZ, chunkX - 1, chunkZ + 1)
                || !view.covers(centerX, centerZ, chunkX + 1, chunkZ - 1) || !view.covers(centerX, centerZ, chunkX - 1, chunkZ - 1));
    }

    public void add(ServerPlayer player, long pos) {
        final View old = this.views.get(player);
        this.views.put(player, this.change(player, old, this.viewAt(player, ChunkPos.getX(pos), ChunkPos.getZ(pos))));
    }

    public void remove(ServerPlayer player) {
        final View old = this.views.remove(player);
        if (old != null) {
            this.change(player, old, null);
        }
    }

    public void movePlayer(long currentPos, ServerPlayer player) {
        this.add(player, currentPos);
    }

    private View viewAt(ServerPlayer player, int x, int z) {
        // + 1: a client needs the ring outside its render distance to draw the chunks at its edge
        return new View(x, z, ((PlayerClientVDTracking) player).superchunk$getClientViewDistanceRaw() + 1, this.watchDistance);
    }

    /**
     * Moves the player from one view to another (either may be null) and returns the new one. The
     * index goes first: whatever a listener sets off may ask who is tracking the chunk.
     */
    private View change(ServerPlayer player, View old, View now) {
        if (now == null) {
            this.playerAreaMap.remove(player);
        } else if (old == null) {
            this.playerAreaMap.add(player, now.x, now.z, now.reach());
        } else if (now.equals(old)) {
            return old;
        } else {
            this.playerAreaMap.update(player, now.x, now.z, now.reach());
        }

        if (old != null && this.removeListener != null) {
            final int reach = old.reach();
            for (int x = old.x - reach; x <= old.x + reach; x++) {
                for (int z = old.z - reach; z <= old.z + reach; z++) {
                    if (old.contains(x, z) && (now == null || !now.contains(x, z))) {
                        this.removeListener.accept(player, x, z);
                    }
                }
            }
        }
        if (now != null && this.addListener != null) {
            final int reach = now.reach();
            final LongArrayList entered = new LongArrayList();
            for (int x = now.x - reach; x <= now.x + reach; x++) {
                for (int z = now.z - reach; z <= now.z + reach; z++) {
                    if (now.contains(x, z) && (old == null || !old.contains(x, z))) {
                        entered.add(ChunkPos.asLong(x, z));
                    }
                }
            }
            // 1.20.1 has no per-player send queue that sorts; the order of these calls is the order on the wire.
            final int cx = now.x;
            final int cz = now.z;
            entered.sort((a, b) -> Integer.compare(distanceSquared(a, cx, cz), distanceSquared(b, cx, cz)));
            for (int i = 0; i < entered.size(); i++) {
                final long pos = entered.getLong(i);
                this.addListener.accept(player, ChunkPos.getX(pos), ChunkPos.getZ(pos));
            }
        }
        return now;
    }

    private static int distanceSquared(long pos, int x, int z) {
        final int dx = ChunkPos.getX(pos) - x;
        final int dz = ChunkPos.getZ(pos) - z;
        return dx * dx + dz * dz;
    }

    public interface Listener {
        void accept(ServerPlayer player, int chunkX, int chunkZ);
    }
}
