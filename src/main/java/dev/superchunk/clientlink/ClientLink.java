package dev.superchunk.clientlink;

import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The server half of the fast path for clients that run the SuperChunk Client mod ({@code player.clientLink}).
 *
 * <p>In testing: the SuperChunk Client mod is not released, and it is not confirmed that it will be.
 *
 * <p>Such a client says hello on an optional channel after login. The server answers with what it grants, and
 * from then on sends that player's chunks differently in three ways, all inside vanilla's
 * {@code PlayerChunkSender} and with vanilla's own packets, batches and acknowledgements:
 * <ul>
 * <li>the chunks-per-tick figure the client reports with every acknowledged batch is followed up to
 * {@code player.clientLink.maxChunksPerTick} instead of vanilla's 64. The linked client measures how fast it
 * and its connection really get through chunks and asks for that;</li>
 * <li>chunks in the direction the player looks are sent before the ones behind
 * ({@code player.clientLink.cameraOrder}), and a chunk that is not ready yet no longer holds up the ready ones
 * behind it in the order;</li>
 * <li>sending pauses while more than {@code player.clientLink.maxInFlightChunks} chunks are unacknowledged or
 * the oldest unacknowledged batch has waited {@code player.clientLink.maxInFlightMillis} longer than the
 * shortest acknowledgement of late (the connection's round trip), on top of vanilla's window of ten batches.
 * The client acknowledges a batch once it has applied it, so that bounds what a stalled or slow client can
 * pile up, in memory on the server and in time ahead of everything else the server sends that player.</li>
 * </ul>
 * Building chunk packets is server-thread work, so everything past vanilla's 64 per tick has to fit in a time
 * allowance per tick shared by all linked players: at most {@code player.clientLink.tickBudgetMillis}, and less
 * as the server's own ticks get longer, down to nothing (vanilla's 64) when they take 45 ms or more.
 *
 * <p>A client that never says hello is sent to exactly as before: every hook returns at once for a sender that
 * is not linked. The link is only made once all four hooks of the mixin have been seen running, so a mod that
 * replaces part of {@code PlayerChunkSender} leaves such players on the normal path instead of half linked.
 * Singleplayer and LAN hosts (memory connections) are left alone too; vanilla already hands them everything
 * that is ready each tick.
 */
public final class ClientLink {
    public static final int PROTOCOL = 1;
    public static final int FLAG_CAMERA_ORDER = 1;
    /** A linked connection gets at most one answer to a repeated hello per this many nanoseconds (one second). */
    public static final long REPEAT_HELLO_GAP_NANOS = 1_000_000_000L;
    private static final int VANILLA_MAX_PER_TICK = 64;
    /** Chunks this close to the player (squared, in chunks) are never ranked down for being behind. */
    private static final int NEAR_SQ = 9;
    /** cos(70 degrees): half of the cone that counts as "in front". */
    private static final float CONE_COS = 0.342F;
    /** A chunk behind the player ranks like one in front that is twice as far away. */
    private static final float BEHIND_WEIGHT = 4.0F;
    /** Not-ready chunks looked at per call beyond the number wanted, so a slow generator cannot make every tick walk the whole list. */
    private static final int EXTRA_PROBES = 128;
    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-ClientLink");

    // ---- server thread only ---------------------------------------------------------------------
    /** Set by the hooks of any sender, linked or not: proof that each of them is in place. */
    public static boolean sawBeforeSend, sawCollect, sawAfterSend;
    private static int budgetTick = Integer.MIN_VALUE;
    private static long budgetUsedNanos;
    private static double nanosPerChunk = 60_000.0;
    private static long statCalls, statNanos, statMaxNanos, statPending, statProbes, statSent;

    private ClientLink() {
    }

    /** Server thread: a client asked for the link. */
    static void onHello(ClientLinkPayloads.Hello hello, IPayloadContext context) {
        if (!ClientLinkConfig.ENABLED || hello.protocol() != PROTOCOL || !(context.player() instanceof ServerPlayer player)) {
            return; // no answer: the client stays on the normal path
        }
        if (!((Object) player.connection.chunkSender instanceof ClientLinkSender sender)) {
            return; // the mixin is not on the sender
        }
        int perTick = Math.max(1, Math.min(hello.maxChunksPerTick(), ClientLinkConfig.MAX_CHUNKS_PER_TICK));
        int flags = hello.flags() & (ClientLinkConfig.CAMERA_ORDER ? FLAG_CAMERA_ORDER : 0);
        sender.superchunk$requestLink(player, perTick, ClientLinkConfig.MAX_IN_FLIGHT_CHUNKS, flags);
    }

    /**
     * Tell the client what it was granted. Called by the sender when it turns the link on ({@code first}), and
     * again when a linked client repeats its hello, at most once per {@link #REPEAT_HELLO_GAP_NANOS} and
     * without a log line.
     */
    public static void grant(ServerPlayer player, int perTick, int maxInFlight, int flags, boolean first) {
        PacketDistributor.sendToPlayer(player, new ClientLinkPayloads.Grant(PROTOCOL, perTick, maxInFlight, flags));
        if (!first) {
            return;
        }
        LOGGER.info("[SuperChunk-ClientLink] {} is linked: up to {} chunks per tick, {} in flight{}", player.getGameProfile().getName(),
            perTick, maxInFlight, (flags & FLAG_CAMERA_ORDER) != 0 ? ", chunks in view first" : "");
    }

    /**
     * Server-thread time this tick may spend on chunk packets past vanilla's 64 per player: half of what the
     * server's recent ticks leave of 45 ms, and never more than the configured figure. A server whose ticks
     * take 45 ms or longer gets none, and its linked players are sent to at vanilla's rate.
     */
    static long tickBudgetNanos(MinecraftServer server) {
        double headroom = (45.0 - server.getCurrentSmoothedTickTime()) * 0.5;
        return (long) (Math.max(0.0, Math.min(ClientLinkConfig.TICK_BUDGET_MILLIS, headroom)) * 1e6);
    }

    /**
     * How many chunks a linked sender may put in this tick's batch: what it asked for up to vanilla's 64, and
     * past that only what still fits in the tick's allowance at the measured cost of building a chunk packet.
     */
    public static int limitForTick(MinecraftServer server, int wanted) {
        if (wanted <= VANILLA_MAX_PER_TICK) {
            return wanted;
        }
        newTick(server);
        long left = tickBudgetNanos(server) - budgetUsedNanos;
        long extra = left <= 0L ? 0L : (long) (left / Math.max(1_000.0, nanosPerChunk));
        return (int) Math.min(wanted, VANILLA_MAX_PER_TICK + extra);
    }

    /** A linked sender built and queued {@code chunks} chunk packets in {@code nanos}. */
    public static void account(MinecraftServer server, int chunks, long nanos) {
        if (chunks <= 0 || nanos <= 0L) {
            return;
        }
        double sample = Math.min((double) nanos / chunks, nanosPerChunk * 4.0 + 20_000.0);
        nanosPerChunk += (sample - nanosPerChunk) / 16.0;
        if (chunks > VANILLA_MAX_PER_TICK) {
            newTick(server);
            budgetUsedNanos += nanos * (chunks - VANILLA_MAX_PER_TICK) / chunks;
        }
    }

    private static void newTick(MinecraftServer server) {
        int tick = server.getTickCount();
        if (tick != budgetTick) {
            budgetTick = tick;
            budgetUsedNanos = 0L;
        }
    }

    /**
     * The next {@code count} chunks to send to a linked player: the ready ones among the pending chunks,
     * nearest first, with chunks outside a 140 degree cone around the player's view direction ranked as if
     * they were twice as far away when {@code cameraOrder} is set. Chunks that are not ready stay pending;
     * at most {@code count + 128} candidates are looked at.
     */
    public static List<LevelChunk> select(LongSet pending, ChunkMap chunkMap, ChunkPos center, ServerPlayer player, int count, boolean cameraOrder) {
        int size = pending.size();
        if (count <= 0 || size == 0) {
            return List.of();
        }
        long t0 = System.nanoTime();
        float yaw = player.getYRot() * ((float) Math.PI / 180.0F);
        float fx = -(float) Math.sin(yaw), fz = (float) Math.cos(yaw);
        long[] order = new long[size];
        long[] positions = new long[size];
        int i = 0;
        for (LongIterator it = pending.iterator(); it.hasNext() && i < size; i++) {
            long pos = it.nextLong();
            int dx = ChunkPos.getX(pos) - center.x, dz = ChunkPos.getZ(pos) - center.z;
            float key = (float) dx * dx + (float) dz * dz;
            if (cameraOrder && key > NEAR_SQ && dx * fx + dz * fz < CONE_COS * (float) Math.sqrt(key)) {
                key *= BEHIND_WEIGHT;
            }
            positions[i] = pos;
            // keys are not negative, so their float bits sort like the numbers; the index breaks ties
            order[i] = ((long) Float.floatToIntBits(key) << 32) | i;
        }
        Arrays.sort(order, 0, i);
        List<LevelChunk> out = new ArrayList<>(Math.min(count, i));
        int probes = 0, maxProbes = Math.min(i, count + EXTRA_PROBES);
        for (; probes < maxProbes && out.size() < count; probes++) {
            LevelChunk chunk = chunkMap.getChunkToSend(positions[(int) order[probes]]);
            if (chunk != null) {
                out.add(chunk);
            }
        }
        long nanos = System.nanoTime() - t0;
        statCalls++;
        statNanos += nanos;
        statMaxNanos = Math.max(statMaxNanos, nanos);
        statPending += size;
        statProbes += probes;
        statSent += out.size();
        if (statCalls >= 200) {
            LOGGER.info("[SuperChunk-ClientLink] choosing chunks, last {} calls: {} us on average, {} us at most; {} pending, {} looked at and {} sent per call; "
                    + "{} us to build a packet; tick allowance now {} ms",
                statCalls, statNanos / statCalls / 1000L, statMaxNanos / 1000L, statPending / statCalls, statProbes / statCalls, statSent / statCalls,
                (long) (nanosPerChunk / 1000.0), String.format(java.util.Locale.ROOT, "%.1f", tickBudgetNanos(player.server) / 1e6));
            statCalls = statNanos = statMaxNanos = statPending = statProbes = statSent = 0L;
        }
        return out;
    }
}
