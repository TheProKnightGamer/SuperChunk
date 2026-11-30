package dev.superchunk.mixin.clientlink;

import dev.superchunk.clientlink.ClientLink;
import dev.superchunk.clientlink.ClientLinkConfig;
import dev.superchunk.clientlink.ClientLinkSender;
import it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * {@code player.clientLink}: how chunks are sent to a player whose client asked for the link (see
 * {@link ClientLink}). Every hook returns at once for a sender that is not linked.
 *
 * <p>The count of chunks in flight is this mixin's own, next to vanilla's count of unacknowledged batches,
 * and it is corrected from vanilla's count before every send: it never covers more batches than vanilla still
 * waits for, and it is zero when vanilla waits for none. So even if acknowledgements stopped reaching the hook
 * here, a linked player could not be starved by a count that only grows.
 */
@Mixin(PlayerChunkSender.class)
public abstract class MixinPlayerChunkSenderClientLink implements ClientLinkSender {
    @Shadow
    @Final
    private LongSet pendingChunks;
    @Shadow
    @Final
    private boolean memoryConnection;
    @Shadow
    private float desiredChunksPerTick;
    @Shadow
    private float batchQuota;
    @Shadow
    private int unacknowledgedBatches;

    @Unique
    private boolean superchunk$linked;
    /** The player whose client asked for the link and has not been answered yet. */
    @Unique
    private ServerPlayer superchunk$linkRequester;
    @Unique
    private int superchunk$linkFlags;
    @Unique
    private float superchunk$linkMaxPerTick;
    @Unique
    private int superchunk$linkMaxInFlight;
    @Unique
    private boolean superchunk$linkCameraOrder;
    /** Sizes and send times of the batches sent since the link and not acknowledged yet, oldest first. */
    @Unique
    private IntArrayFIFOQueue superchunk$linkBatches;
    @Unique
    private LongArrayFIFOQueue superchunk$linkBatchTimes;
    @Unique
    private int superchunk$linkInFlight;
    /**
     * Shortest time from sending a batch to its acknowledgement seen recently: the connection's round trip plus
     * the client's time to apply a batch when nothing queues. The time bound on what is in flight counts from
     * here, so a far-away player is not held to a bound that a nearby one needs.
     */
    @Unique
    private long superchunk$linkAckFloor, superchunk$linkAckFloorNext;
    @Unique
    private int superchunk$linkAckCount;
    /** Batches that were on their way when the link was made; they are acknowledged before the ones in the queue. */
    @Unique
    private int superchunk$linkEarlierBatches;
    /** Set while a linked send is running, for the collection hook. */
    @Unique
    private ServerPlayer superchunk$linkPlayer;
    @Unique
    private long superchunk$linkSendStart;
    @Unique
    private int superchunk$linkSent;
    /** When this linked sender last answered a hello (the grant included), for the repeat limit below. */
    @Unique
    private long superchunk$linkLastAnswer;

    @Override
    public void superchunk$requestLink(ServerPlayer player, int maxChunksPerTick, int maxInFlightChunks, int flags) {
        if (this.memoryConnection) {
            return;
        }
        if (this.superchunk$linked) {
            // A client says hello once per connection. A repeat on a linked connection is answered at most once
            // per ClientLink.REPEAT_HELLO_GAP_NANOS, without a log line, and ignored in between: a client that
            // sends hello over and over gets no packet per hello and no line in the server log.
            long now = System.nanoTime();
            if (now - this.superchunk$linkLastAnswer < ClientLink.REPEAT_HELLO_GAP_NANOS) {
                return;
            }
            this.superchunk$linkLastAnswer = now;
        }
        this.superchunk$linkMaxPerTick = maxChunksPerTick;
        this.superchunk$linkMaxInFlight = maxInFlightChunks;
        this.superchunk$linkFlags = flags;
        this.superchunk$linkCameraOrder = (flags & ClientLink.FLAG_CAMERA_ORDER) != 0;
        if (this.superchunk$linked) {
            ClientLink.grant(player, maxChunksPerTick, maxInFlightChunks, flags, false); // asked again: same answer
        } else {
            this.superchunk$linkRequester = player; // answered with the next acknowledged batch
        }
    }

    @Override
    public boolean superchunk$linked() {
        return this.superchunk$linked;
    }

    @Unique
    private void superchunk$forgetOldestBatch() {
        if (this.superchunk$linkEarlierBatches > 0) {
            this.superchunk$linkEarlierBatches--;
        } else if (!this.superchunk$linkBatches.isEmpty()) {
            this.superchunk$linkInFlight -= this.superchunk$linkBatches.dequeueInt();
            this.superchunk$linkBatchTimes.dequeueLong();
        }
    }

    /** An acknowledgement came for a batch sent {@code nanos} ago: keep the floor (minimum over the last 64). */
    @Unique
    private void superchunk$ackTook(long nanos) {
        this.superchunk$linkAckFloorNext = Math.min(this.superchunk$linkAckFloorNext, nanos);
        if (nanos < this.superchunk$linkAckFloor) {
            this.superchunk$linkAckFloor = nanos;
        }
        if (++this.superchunk$linkAckCount >= 64) {
            this.superchunk$linkAckFloor = this.superchunk$linkAckFloorNext;
            this.superchunk$linkAckFloorNext = Long.MAX_VALUE;
            this.superchunk$linkAckCount = 0;
        }
    }

    @Inject(method = "sendNextChunks(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At("HEAD"), cancellable = true, require = 0)
    private void superchunk$linkBeforeSend(ServerPlayer player, CallbackInfo ci) {
        ClientLink.sawBeforeSend = true;
        if (!this.superchunk$linked) {
            return;
        }
        // vanilla's count is the truth: never more batches on our books than it still waits for
        int outstanding = Math.max(0, this.unacknowledgedBatches);
        while (this.superchunk$linkEarlierBatches + this.superchunk$linkBatches.size() > outstanding) {
            this.superchunk$forgetOldestBatch();
        }
        if (this.superchunk$linkBatches.isEmpty()) {
            this.superchunk$linkInFlight = 0;
        }
        long now = System.nanoTime();
        long floor = this.superchunk$linkAckFloor == Long.MAX_VALUE ? 0L : Math.min(this.superchunk$linkAckFloor, 1_000_000_000L);
        if (this.superchunk$linkInFlight >= this.superchunk$linkMaxInFlight
            || !this.superchunk$linkBatchTimes.isEmpty() && now - this.superchunk$linkBatchTimes.firstLong() > floor + ClientLinkConfig.MAX_IN_FLIGHT_NANOS) {
            ci.cancel(); // the client has enough on its way, or is slow to answer: wait for acknowledgements
            return;
        }
        this.superchunk$linkPlayer = player;
        this.superchunk$linkSent = 0;
        this.superchunk$linkSendStart = now;
    }

    @Inject(method = "sendNextChunks(Lnet/minecraft/server/level/ServerPlayer;)V", at = @At("RETURN"), require = 0)
    private void superchunk$linkAfterSend(ServerPlayer player, CallbackInfo ci) {
        ClientLink.sawAfterSend = true;
        if (this.superchunk$linkPlayer != null) {
            this.superchunk$linkPlayer = null;
            ClientLink.account(player.server, this.superchunk$linkSent, System.nanoTime() - this.superchunk$linkSendStart);
        }
    }

    @Inject(method = "collectChunksToSend", at = @At("HEAD"), cancellable = true, require = 0)
    private void superchunk$linkCollect(ChunkMap chunkMap, ChunkPos playerPos, CallbackInfoReturnable<List<LevelChunk>> cir) {
        ClientLink.sawCollect = true;
        ServerPlayer player = this.superchunk$linkPlayer;
        if (player == null) {
            return; // not linked
        }
        int count = Math.min(Mth.floor(this.batchQuota), this.superchunk$linkMaxInFlight - this.superchunk$linkInFlight);
        count = ClientLink.limitForTick(player.server, count);
        List<LevelChunk> list = ClientLink.select(this.pendingChunks, chunkMap, playerPos, player, count, this.superchunk$linkCameraOrder);
        for (LevelChunk chunk : list) {
            this.pendingChunks.remove(chunk.getPos().toLong());
        }
        if (!list.isEmpty()) {
            // vanilla counts a batch as sent exactly when this list is not empty
            this.superchunk$linkBatches.enqueue(list.size());
            this.superchunk$linkBatchTimes.enqueue(System.nanoTime());
            this.superchunk$linkInFlight += list.size();
            this.superchunk$linkSent = list.size();
        }
        cir.setReturnValue(list);
    }

    @Inject(method = "onChunkBatchReceivedByClient(F)V", at = @At("TAIL"), require = 0)
    private void superchunk$linkAcknowledged(float desired, CallbackInfo ci) {
        if (!this.superchunk$linked) {
            ServerPlayer requester = this.superchunk$linkRequester;
            if (requester == null || !(ClientLink.sawBeforeSend && ClientLink.sawCollect && ClientLink.sawAfterSend)) {
                return; // not asked for, or a hook is missing: this player stays on the normal path
            }
            // this hook runs too, so all four are in place
            this.superchunk$linkRequester = null;
            this.superchunk$linkBatches = new IntArrayFIFOQueue();
            this.superchunk$linkBatchTimes = new LongArrayFIFOQueue();
            this.superchunk$linkInFlight = 0;
            this.superchunk$linkEarlierBatches = Math.max(0, this.unacknowledgedBatches);
            this.superchunk$linkAckFloor = Long.MAX_VALUE;
            this.superchunk$linkAckFloorNext = Long.MAX_VALUE;
            this.superchunk$linkAckCount = 0;
            this.superchunk$linked = true;
            this.superchunk$linkLastAnswer = System.nanoTime();
            ClientLink.grant(requester, (int) this.superchunk$linkMaxPerTick, this.superchunk$linkMaxInFlight, this.superchunk$linkFlags, true);
        } else {
            if (this.superchunk$linkEarlierBatches == 0 && !this.superchunk$linkBatchTimes.isEmpty()) {
                this.superchunk$ackTook(System.nanoTime() - this.superchunk$linkBatchTimes.firstLong());
            }
            this.superchunk$forgetOldestBatch();
            if (this.superchunk$linkBatches.isEmpty()) {
                this.superchunk$linkInFlight = 0;
            }
        }
        // vanilla has just clamped the client's figure to 64; a linked client is followed up to the grant
        this.desiredChunksPerTick = Float.isNaN(desired) ? 0.01F : Mth.clamp(desired, 0.01F, this.superchunk$linkMaxPerTick);
    }
}
