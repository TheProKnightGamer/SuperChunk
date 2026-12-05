package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common;

import dev.superchunk.com.ishland.c2me.base.common.scheduler.IVanillaChunkManager;
import dev.superchunk.com.ishland.c2me.base.common.scheduler.SchedulingManager;
import dev.superchunk.com.ishland.c2me.base.mixin.access.IThreadedAnvilChunkStorage;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.structs.ChunkSystemExecutors;
import dev.superchunk.com.ishland.flowsched.scheduler.ExceptionHandlingAction;
import dev.superchunk.com.ishland.flowsched.scheduler.ItemHolder;
import dev.superchunk.com.ishland.flowsched.scheduler.ItemStatus;
import dev.superchunk.com.ishland.flowsched.scheduler.KeyStatusPair;
import dev.superchunk.com.ishland.flowsched.scheduler.StatusAdvancingScheduler;
import dev.superchunk.com.ishland.flowsched.util.Assertions;
import io.reactivex.rxjava3.core.Scheduler;
import it.unimi.dsi.fastutil.longs.Long2IntMap;
import it.unimi.dsi.fastutil.longs.Long2IntMaps;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.server.level.progress.ChunkProgressListener;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.util.thread.BlockableEventLoop;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.Executor;

public class TheChunkSystem extends StatusAdvancingScheduler<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> {

    private final Logger LOGGER;

    private final Long2IntMap managedTickets = Long2IntMaps.synchronize(new Long2IntOpenHashMap());
    private final SchedulingManager schedulingManager;
    private final ChunkMap tacs;

    public TheChunkSystem(ChunkMap tacs) {
        super(TheSpeedyObjectFactory.INSTANCE);
        this.tacs = tacs;
        this.schedulingManager =  ((IVanillaChunkManager) tacs).c2me$getSchedulingManager();
        this.LOGGER = LoggerFactory.getLogger("ChunkAccess System of %s".formatted(((IThreadedAnvilChunkStorage) tacs).getWorld().dimension().location()));
        managedTickets.defaultReturnValue(NewChunkStatus.vanillaLevelToStatus.length - 1);
    }

    /**
     * SuperChunk: runs a task at once on the server thread, else queues it there. The chunk futures
     * handed to vanilla and other mods complete through this, so their callbacks run on the server
     * thread as in vanilla, where a FlowSched worker completing a future (an unload failing pending
     * requests, for one) used to run them on that worker instead. Once the server is stopping,
     * {@code MinecraftServer.execute} runs tasks inline on the calling thread, so Chunky's ticket
     * removal then raced {@code DistanceManager.removeTicketsOnClosing} and the NPE skipped the world save
     * (found on neo-1.21.1 2026-10-08; same code here).
     */
    final Executor vanillaCompletionExecutor = this::runOnMainThread;

    private void runOnMainThread(Runnable command) {
        final BlockableEventLoop<Runnable> mainThread = ((IThreadedAnvilChunkStorage) this.tacs).getMainThreadExecutor();
        if (mainThread.isSameThread()) {
            command.run();
        } else {
            mainThread.execute(command);
        }
    }

    @Override
    protected Executor getBackgroundExecutor() {
        return ChunkSystemExecutors.consolidatingBackgroundExecutor;
    }

    @Override
    protected Scheduler getSchedulerBackedByBackgroundExecutor() {
        return ChunkSystemExecutors.consolidatingBackgroundScheduler;
    }

    @Override
    protected ItemStatus<ChunkPos, ChunkState, ChunkLoadingContext> getUnloadedStatus() {
        return NewChunkStatus.NEW;
    }

    @Override
    protected ChunkLoadingContext makeContext(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder, ItemStatus<ChunkPos, ChunkState, ChunkLoadingContext> nextStatus, KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] dependencies, boolean isUpgrade) {
        Assertions.assertTrue(nextStatus instanceof NewChunkStatus);

        int radius;
        if (dependencies.length == 0) {
            radius = 0;
        } else {
            int actualDependencies = dependencies.length + 1;
            radius = (int) ((Math.sqrt(actualDependencies) - 1) / 2);
            Assertions.assertTrue((radius * 2 + 1) * (radius * 2 + 1) == actualDependencies);
        }

        // Forge 1.20.1 (plan §1.1/§1.3): no StaticCache2D — collect the flowsched holder square
        // instead, z-outer/x-inner exactly like vanilla ChunkMap.getChunkRangeFuture
        // (src1201:283-287) so ChunkLoadingContext.chunks() yields the row-major
        // List<ChunkAccess> that 1.20.1 ChunkStatus.generate / WorldGenRegion expect.
        final ChunkPos center = holder.getKey();
        final List<ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface>> chunkHolders =
                new ObjectArrayList<>((radius * 2 + 1) * (radius * 2 + 1));
        // SuperChunk: the neighbours are this item's dependencies, which it holds by slot
        // (dependencySlot): no position object and table lookup per neighbour. A neighbour beyond
        // the slots or one not found there is looked up as before.
        final boolean slots = DEPENDENCY_SLOTS && radius > 0 && radius <= DEPENDENCY_SLOT_RADIUS;
        // The widest list (the chunks within 8) is the same for every generation step of a chunk
        // as long as it keeps its tickets on them, so it is built for the first step and kept
        // with the item (ItemHolder#getDependencyView) for the steps that follow. Nothing
        // changes the list: ChunkLoadingContext#chunks() reads the holders' chunks afresh.
        final boolean keep = slots && REUSE_NEIGHBOUR_TABLE && radius == DEPENDENCY_SLOT_RADIUS;
        if (keep) {
            @SuppressWarnings("unchecked")
            final List<ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface>> kept =
                    (List<ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface>>) holder.getDependencyView();
            if (kept != null) {
                return new ChunkLoadingContext(holder, this.tacs, this.schedulingManager, kept, radius, dependencies);
            }
        }
        final int epoch = keep ? holder.dependencyEpoch() : 0;
        // the wide list reads all its neighbours from one copy; a narrow one asks for its few
        final ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?>[] held =
                slots && radius > 2 ? holder.dependencyHoldersBySlot(DEPENDENCY_SLOT_COUNT) : null;
        boolean lookedUp = false;
        for (int z = -radius; z <= radius; z++) {
            for (int x = -radius; x <= radius; x++) {
                if (x == 0 && z == 0) {
                    chunkHolders.add(holder);
                    continue;
                }
                ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> neighbour = null;
                if (slots) {
                    final int slot = (z + DEPENDENCY_SLOT_RADIUS) * DEPENDENCY_SLOT_SIDE + (x + DEPENDENCY_SLOT_RADIUS);
                    @SuppressWarnings("unchecked")
                    final ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> bySlot =
                            (ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface>)
                                    (held != null ? held[slot] : holder.dependencyHolder(slot));
                    neighbour = bySlot;
                }
                if (neighbour == null) {
                    lookedUp = true;
                    neighbour = this.getHolder(new ChunkPos(center.x + x, center.z + z));
                }
                chunkHolders.add(neighbour);
            }
        }
        if (keep && held != null && !lookedUp) {
            holder.setDependencyView(chunkHolders, epoch);
        }

        return new ChunkLoadingContext(holder, this.tacs, this.schedulingManager, chunkHolders, radius, dependencies);
    }

    private static final boolean DEPENDENCY_SLOTS = NewChunkStatus.DEPENDENCY_SLOTS;
    private static final int DEPENDENCY_SLOT_RADIUS = NewChunkStatus.DEPENDENCY_SLOT_RADIUS;
    private static final int DEPENDENCY_SLOT_SIDE = NewChunkStatus.DEPENDENCY_SLOT_SIDE;
    private static final int DEPENDENCY_SLOT_COUNT = NewChunkStatus.DEPENDENCY_SLOT_COUNT;
    /** SuperChunk: kill switch for keeping the neighbour list ({@code -Dsuperchunk.scheduler.reuseNeighbourTable=false}). */
    private static final boolean REUSE_NEIGHBOUR_TABLE =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.scheduler.reuseNeighbourTable", "true"));

    @Override
    protected int dependencySlot(ChunkPos item, ChunkPos dependency) {
        return DEPENDENCY_SLOTS ? NewChunkStatus.dependencySlot(dependency.x - item.x, dependency.z - item.z) : -1;
    }

    @Override
    protected int dependencySlotCount() {
        return DEPENDENCY_SLOT_COUNT;
    }

    @Override
    protected int oppositeDependencySlot(int slot) {
        // the square is symmetric about its centre, so the way back is the mirrored slot
        return DEPENDENCY_SLOT_COUNT - 1 - slot;
    }

    /**
     * SuperChunk: the items by position, one per place in a 64 x 64 window that wraps around:
     * {@link #recallHolder}. A generating chunk asks for its 288 neighbours once each, and nearly
     * all of them are in here from the chunk before it, so the scheduler's hash table (a
     * position object made, hashed and compared per lookup) is asked for a few per chunk
     * instead. An entry is only a guess: it is checked by its position
     * ({@link ItemHolder#keyTag}), and whoever uses it finds out under the item's monitor whether
     * it has been removed. Elements are read and written through the handle, so an item is seen
     * with its tag in place. Kill switch {@code -Dsuperchunk.scheduler.holderCache=false}.
     */
    private static final boolean HOLDER_CACHE =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.scheduler.holderCache", "true"));
    private static final int HOLDER_CACHE_BITS = 6;
    private static final int HOLDER_CACHE_MASK = (1 << HOLDER_CACHE_BITS) - 1;
    private static final java.lang.invoke.VarHandle HOLDER_CACHE_ELEMENT =
            java.lang.invoke.MethodHandles.arrayElementVarHandle(ItemHolder[].class);
    private final ItemHolder<?, ?, ?, ?>[] holderCache = HOLDER_CACHE ? new ItemHolder[1 << (2 * HOLDER_CACHE_BITS)] : null;

    private static int holderCacheIndex(int x, int z) {
        return (x & HOLDER_CACHE_MASK) << HOLDER_CACHE_BITS | (z & HOLDER_CACHE_MASK);
    }

    @SuppressWarnings("unchecked")
    @Override
    protected ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> recallHolder(ChunkPos item, int slot) {
        if (this.holderCache == null) {
            return null;
        }
        final int x = item.x + slot % DEPENDENCY_SLOT_SIDE - DEPENDENCY_SLOT_RADIUS;
        final int z = item.z + slot / DEPENDENCY_SLOT_SIDE - DEPENDENCY_SLOT_RADIUS;
        final ItemHolder<?, ?, ?, ?> holder = (ItemHolder<?, ?, ?, ?>) HOLDER_CACHE_ELEMENT.getAcquire(this.holderCache, holderCacheIndex(x, z));
        return holder != null && holder.keyTag() == ChunkPos.asLong(x, z)
                ? (ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface>) holder : null;
    }

    @Override
    protected void rememberHolder(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder) {
        if (this.holderCache != null) {
            final ChunkPos pos = holder.getKey();
            HOLDER_CACHE_ELEMENT.setRelease(this.holderCache, holderCacheIndex(pos.x, pos.z), holder);
        }
    }

    @Override
    protected ChunkPos dependencyKey(ChunkPos item, int slot) {
        return new ChunkPos(item.x + slot % DEPENDENCY_SLOT_SIDE - DEPENDENCY_SLOT_RADIUS,
                item.z + slot / DEPENDENCY_SLOT_SIDE - DEPENDENCY_SLOT_RADIUS);
    }


    @Override
    protected ExceptionHandlingAction handleTransactionException(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder, ItemStatus<ChunkPos, ChunkState, ChunkLoadingContext> nextStatus, boolean isUpgrade, Throwable throwable) {
        // Forge 1.20.1: MinecraftServer.reportChunkLoadFailure / ChunkStorage.storageInfo() do not
        // exist (1.20.5+) — vanilla 1.20.1 handleChunkLoadFailure just logs; so do we (plan §1.1).
        if (isUpgrade) {
            LOGGER.error("Error upgrading chunk {} to \"{}\"", holder.getKey(), nextStatus, throwable);
        } else {
            LOGGER.error("Error downgrading chunk {} to \"{}\"", holder.getKey(), nextStatus, throwable);
        }
        return ExceptionHandlingAction.MARK_BROKEN;
    }

    /** SuperChunk: when {@link #superchunk$failStuckWaiters} may walk next, and when it may log next. */
    private long superchunk$nextStuckSweep;
    private final java.util.concurrent.atomic.AtomicLong superchunk$nextStuckLog = new java.util.concurrent.atomic.AtomicLong(System.nanoTime());
    private final java.util.concurrent.atomic.AtomicInteger superchunk$stuckUnlogged = new java.util.concurrent.atomic.AtomicInteger();

    /**
     * SuperChunk: called every server tick. While some chunk is broken, at most once a second, fail
     * the loads stuck behind one ({@link StatusAdvancingScheduler#failWaitersBehindBroken}); the
     * walk from a broken chunk's own tick change catches most of them sooner.
     */
    public void superchunk$failStuckWaiters() {
        if (ItemHolder.brokenItemCount() == 0) {
            return;
        }
        final long now = System.nanoTime();
        if (now - this.superchunk$nextStuckSweep < 0L) {
            return;
        }
        this.superchunk$nextStuckSweep = now + 1_000_000_000L;
        this.failWaitersBehindBroken();
    }

    @Override
    protected void onStuckWaitersFailed(int count) {
        final int total = this.superchunk$stuckUnlogged.addAndGet(count);
        final long now = System.nanoTime();
        final long next = this.superchunk$nextStuckLog.get();
        if (now - next >= 0L && this.superchunk$nextStuckLog.compareAndSet(next, now + 10_000_000_000L)) {
            this.superchunk$stuckUnlogged.addAndGet(-total);
            LOGGER.warn("{} chunk loads can never finish because they wait on a chunk that failed to generate (see the "
                    + "\"Error upgrading chunk\" errors); ended them as unloaded so Chunky and other waiters move on", total);
        }
    }

    @Override
    protected void onItemCreation(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder) {
        super.onItemCreation(holder);
        holder.setKeyTag(holder.getKey().toLong());
        holder.getUserData().set(new NewChunkHolderVanillaInterface(this, holder, ((IThreadedAnvilChunkStorage) this.tacs).getWorld(), ((IThreadedAnvilChunkStorage) this.tacs).getLightingProvider(), this.tacs));
        holder.getItem().set(new ChunkState(null, null, null));
    }

    @Override
    protected void onItemRemoval(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder) {
        super.onItemRemoval(holder);
        if (this.holderCache != null) {
            // not kept alive by the cache; a later item at this place in the window overwrites anyway
            final ChunkPos pos = holder.getKey();
            HOLDER_CACHE_ELEMENT.compareAndSet(this.holderCache, holderCacheIndex(pos.x, pos.z), holder, null);
        }
    }

    @Override
    protected void onItemUpgrade(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder, ItemStatus<ChunkPos, ChunkState, ChunkLoadingContext> statusReached) {
        super.onItemUpgrade(holder, statusReached);
        // SuperChunk player.latencyMetrics: stamp the SERVER_ACCESSIBLE_CHUNK_SENDING completion
        // time so send-latency metrics can log (now - this stamp). Volatile write on the
        // scheduler thread; flag OFF = zero work.
        if (dev.superchunk.config.PlayerLatency.LATENCY_METRICS && statusReached == NewChunkStatus.SERVER_ACCESSIBLE_CHUNK_SENDING) {
            final NewChunkHolderVanillaInterface vanillaHolder = holder.getUserData().get();
            if (vanillaHolder != null) {
                vanillaHolder.superchunk$markSendingReady(System.nanoTime());
            }
        }
        final NewChunkStatus statusReached1 = (NewChunkStatus) statusReached;
        final NewChunkStatus prevStatus = (NewChunkStatus) statusReached.getPrev();
        final ChunkProgressListener listener = ((IThreadedAnvilChunkStorage) this.tacs).getWorldGenerationProgressListener();
        if (listener != null && prevStatus.getEffectiveVanillaStatus() != statusReached1.getEffectiveVanillaStatus()) {
            listener.onStatusChange(holder.getKey(), statusReached1.getEffectiveVanillaStatus());
        }
        if (prevStatus.toChunkLevelType() != statusReached1.toChunkLevelType()) {
            ((IThreadedAnvilChunkStorage) this.tacs).getMainThreadExecutor().execute(
                    () -> ((IThreadedAnvilChunkStorage) this.tacs).invokeOnChunkStatusChange(holder.getKey(), statusReached1.toChunkLevelType()));
        }
    }

    @Override
    protected void onItemDowngrade(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder, ItemStatus<ChunkPos, ChunkState, ChunkLoadingContext> statusReached) {
        super.onItemDowngrade(holder, statusReached);
        final NewChunkStatus statusReached1 = (NewChunkStatus) statusReached;
        final NewChunkStatus prevStatus = (NewChunkStatus) statusReached.getNext();
        final ChunkProgressListener listener = ((IThreadedAnvilChunkStorage) this.tacs).getWorldGenerationProgressListener();
        if (listener != null && prevStatus.getEffectiveVanillaStatus() != statusReached1.getEffectiveVanillaStatus()) {
            listener.onStatusChange(holder.getKey(), statusReached1.getEffectiveVanillaStatus());
        }
        if (prevStatus.toChunkLevelType() != statusReached1.toChunkLevelType()) {
            ((IThreadedAnvilChunkStorage) this.tacs).getMainThreadExecutor().execute(
                    () -> ((IThreadedAnvilChunkStorage) this.tacs).invokeOnChunkStatusChange(holder.getKey(), statusReached1.toChunkLevelType()));
        }
    }

    /**
     * SuperChunk: the full chunks a flushing {@code ChunkMap.saveAllChunks(true)} cannot see, saved
     * on the main thread just before it flushes the storage. Vanilla's flush saves the holders in its
     * holder map and, through {@code processUnloads}, every chunk on its way out. Here a holder leaves
     * that map ({@link NewChunkHolderVanillaInterface#wasAccessibleSinceLastSave()} false) as soon as it
     * drops below SERVER_ACCESSIBLE, but keeps its full chunk until the last unload step
     * ({@code ReadFromDisk.downgradeFromThis}) saves it after a light sync, and can wait there while
     * neighbours still need it. A flush in that window skipped the chunk and returned, so a crash right
     * after {@code /save-all flush} lost ~25% of recently generated chunks (vanilla: none). The later
     * unload save then finds nothing unsaved, as it does after any vanilla save.
     *
     * @return how many chunks were written
     */
    public int saveFullChunksOutsideHolderMap() {
        if (!((IThreadedAnvilChunkStorage) this.tacs).getMainThreadExecutor().isSameThread()) {
            return 0; // the unload steps this races with run on the main thread; never save beside them
        }
        int saved = 0;
        for (ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder : this.snapshotHolders()) {
            final NewChunkHolderVanillaInterface vanillaHolder = holder.getUserData().get();
            if (vanillaHolder == null || vanillaHolder.wasAccessibleSinceLastSave()) {
                continue; // in the holder map: vanilla's own flush loop saved it
            }
            final ChunkState state = holder.getItem().get();
            if (state == null || state.reachedStatus() == null || !state.reachedStatus().isOrAfter(ChunkStatus.FULL)) {
                // Only a chunk that reached FULL here has its block entities attached. A full chunk
                // read from disk as a neighbour's dependency sits below FULL with them still packed
                // in its post-load step, and ChunkSerializer.read leaves it flagged unsaved. Saving
                // it wrote an empty block_entities list over the good copy: a flush or a stop
                // emptied the containers in every such chunk around the loaded area. Vanilla never
                // saves these (ImposterProtoChunk.isUnsaved() is false) and
                // ReadFromDisk.downgradeFromThis has the same guard. Found and fixed by JacyKu (#33).
                continue;
            }
            net.minecraft.world.level.chunk.ChunkAccess chunk = state.chunk();
            // ImposterProtoChunk.isUnsaved() is always false: save the full chunk it wraps, as the unload step does
            if (chunk instanceof net.minecraft.world.level.chunk.ImposterProtoChunk imposter) {
                chunk = imposter.getWrapped();
            }
            if (chunk instanceof net.minecraft.world.level.chunk.LevelChunk && ((IThreadedAnvilChunkStorage) this.tacs).invokeSave(chunk)) {
                saved++;
            }
        }
        return saved;
    }

    public ChunkHolder vanillaIf$setLevel(long pos, int level) {
        assert !Thread.holdsLock(this.managedTickets);
        synchronized (this.managedTickets) {
            final int oldLevel = this.managedTickets.put(pos, level);
            NewChunkStatus oldStatus = c2me$getDeferredStatusFromVanillaLevel(oldLevel);
            NewChunkStatus newStatus = c2me$getDeferredStatusFromVanillaLevel(level);
            final ChunkPos key = new ChunkPos(pos);
            if (oldStatus != newStatus) {
                NewChunkHolderVanillaInterface vanillaHolder;
                ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder;
                boolean shouldReturnVanillaHolder;
                if (newStatus != this.getUnloadedStatus()) {
                    holder = this.addTicket(key, TicketTypeExtension.VANILLA_LEVEL, key, newStatus, NO_OP);
                    shouldReturnVanillaHolder = true;
                } else {
                    this.managedTickets.remove(pos);
                    holder = this.getHolder(key);
                    shouldReturnVanillaHolder = false;
                }
                Assertions.assertTrue(holder != null, "Holder should be managed by the vanilla interface");
                assert holder != null;
                vanillaHolder = holder.getUserData().get();
                if (!Config.useLegacyScheduling) {
                    vanillaHolder.updateDeferredStatus(NewChunkStatus.fromVanillaLevel(level));
                }

                if (oldStatus != this.getUnloadedStatus()) {
                    this.removeTicket(key, TicketTypeExtension.VANILLA_LEVEL, key, oldStatus);
                }
                return shouldReturnVanillaHolder ? vanillaHolder : null;
            } else {
                final ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, NewChunkHolderVanillaInterface> holder = this.getHolder(key);
                NewChunkHolderVanillaInterface vanillaHolder;
                if (holder != null) {
                    vanillaHolder = holder.getUserData().get();

                } else {
                    vanillaHolder = null;
                }
                if (!Config.useLegacyScheduling && vanillaHolder != null) {
                    vanillaHolder.updateDeferredStatus(NewChunkStatus.fromVanillaLevel(level));
                }
                if (newStatus != this.getUnloadedStatus() && vanillaHolder != null) {
                    return vanillaHolder;
                }
                return null;
            }
        }
    }

    private static NewChunkStatus c2me$getDeferredStatusFromVanillaLevel(int level) {
        NewChunkStatus status = NewChunkStatus.fromVanillaLevel(level);
        if (!Config.useLegacyScheduling) {
            if (status == NewChunkStatus.NEW) {
                return status;
            } else if (status.ordinal() < NewChunkStatus.SERVER_ACCESSIBLE.ordinal()) {
                return NewChunkStatus.DEFERRED;
            } else {
                return status;
            }
        } else {
            return status;
        }
    }

    public int vanillaIf$getManagedLevel(long pos) {
        return this.managedTickets.get(pos);
    }
}
