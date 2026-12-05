package dev.superchunk.com.ishland.flowsched.scheduler;

import dev.superchunk.com.ishland.flowsched.util.Assertions;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;

import java.lang.invoke.VarHandle;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.StampedLock;

/**
 * A scheduler that advances status of items.
 *
 * @param <K> the key type
 * @param <V> the item type
 * @param <Ctx> the context type
 */
public abstract class StatusAdvancingScheduler<K, V, Ctx, UserData> {

    public static final Runnable NO_OP = () -> {
    };

    /**
     * SuperChunk: a ticket change marks the item dirty only when a tick has something to do.
     *
     * <p>Every ticket added to or removed from an item used to schedule a tick of it. During
     * worldgen nearly all of them are dependency tickets on neighbours that already sit at their
     * target status and keep it: a generating chunk takes and returns a ticket on each of its 288
     * neighbours within 8 chunks, and about 98% of those leave the neighbour's target status
     * where it was. Counted per generated chunk: about 880 ticket changes and 635 ticks, 380 of
     * them finding nothing to do and most of the rest arriving while the item was busy with
     * another ticket change and re-queueing themselves.
     *
     * <p>A tick only acts on the item's status, its target status and its own pending work. So
     * the tick is left out when, under the item's monitor, the change left the target status
     * where it was and one of two things holds:
     * <ul>
     *   <li>The item's status already is that target. The ticket's own callback has been run by
     *       {@code addTicket} (its status is reached), a status or target change that comes later
     *       schedules its own tick, and work the item itself queued (dependency cleanup) was
     *       marked by the code that queued it.</li>
     *   <li>An upgrade or downgrade of the item is in flight. A tick now would find the item busy
     *       and could only re-arm itself: with the target unchanged there is nothing to cancel.
     *       The action marks the item dirty when it ends, and that tick comes after this change.
     *       A ticket for a status not reached yet gets its callback from {@code setStatus}.</li>
     * </ul>
     * A broken item always gets its tick: that tick is what fails the futures of a new waiter. An
     * item that is short of its target with nothing in flight is ticked as before, so a ticket
     * change still restarts an item that some other path left behind.
     *
     * <p>Kill switch {@code -Dsuperchunk.scheduler.skipSettledTicks=false}.
     */
    static final boolean SKIP_SETTLED_TICKS =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.scheduler.skipSettledTicks", "true"));

    /** SuperChunk: kill switch for {@link #failWaitersBehind}. */
    public static final boolean FAIL_STUCK_WAITERS =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.chunkSystem.failStuckWaiters", "true"));
    /** SuperChunk: how many items one {@link #failWaitersBehind} walk visits at most. */
    public static final int STUCK_WAITER_NODE_BUDGET = 4096;

    private final StampedLock itemsLock = new StampedLock();
    private final Object2ReferenceOpenHashMap<K, ItemHolder<K, V, Ctx, UserData>> items = new Object2ReferenceOpenHashMap<>() {
        @Override
        protected void rehash(int newN) {
            if (n < newN) {
                super.rehash(newN);
            }
        }
    };
    private final ObjectFactory objectFactory;

    protected StatusAdvancingScheduler() {
        this(new ObjectFactory.DefaultObjectFactory());
    }

    protected StatusAdvancingScheduler(ObjectFactory objectFactory) {
        this.objectFactory = Objects.requireNonNull(objectFactory);
    }

    protected abstract Executor getBackgroundExecutor();

    protected Scheduler getSchedulerBackedByBackgroundExecutor() {
        return Schedulers.from(getBackgroundExecutor());
    }

    protected abstract ItemStatus<K, V, Ctx> getUnloadedStatus();

    /**
     * SuperChunk: a small index for {@code dependency} as seen from {@code item}, in
     * {@code [0, dependencySlotCount())}, or -1. A status may name its dependencies by this index
     * instead of by key ({@link KeyStatusPair#slot()}); the item then keeps their bookkeeping in
     * arrays and its tickets are bits on the other side (see
     * {@link ItemHolder#addDependencyTickets}). It must be a function of the two keys alone, with
     * different dependencies of one item getting different indexes, and mutual: when
     * {@code dependency} has a slot from {@code item}, {@code item} has one from {@code dependency}.
     */
    protected int dependencySlot(K item, K dependency) {
        return -1;
    }

    /** SuperChunk: the number of indexes {@link #dependencySlot} hands out. */
    protected int dependencySlotCount() {
        return 0;
    }

    /** SuperChunk: the key with index {@code slot} as seen from {@code item}: {@link #dependencySlot} the other way round. */
    protected K dependencyKey(K item, int slot) {
        throw new UnsupportedOperationException("this scheduler hands out no dependency slots");
    }

    /**
     * SuperChunk: the slot an item has as seen from its dependency at {@code slot}, or -1 to have
     * it worked out from the two keys with {@link #dependencySlot}.
     */
    protected int oppositeDependencySlot(int slot) {
        return -1;
    }

    /**
     * SuperChunk: a guess at the item registered for the dependency at {@code slot} of
     * {@code item}, or null. It must be an item of that key, but may be one that has been
     * removed since: the caller finds that out and looks the key up. Lets an owner that can
     * find most items faster than the table can (the chunk system: by position) skip the lookup.
     */
    protected ItemHolder<K, V, Ctx, UserData> recallHolder(K item, int slot) {
        return null;
    }

    /** SuperChunk: {@code holder} was just looked up or created for a dependency (see {@link #recallHolder}). */
    protected void rememberHolder(ItemHolder<K, V, Ctx, UserData> holder) {
    }

    /** SuperChunk: kill switch for {@link ItemStatus#downgradeIsTrivial} ({@code -Dsuperchunk.scheduler.trivialDowngrades=false}). */
    static final boolean TRIVIAL_DOWNGRADES =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.scheduler.trivialDowngrades", "true"));

    /** SuperChunk: the key of {@code dependency}, one of the dependencies of {@code holder}. */
    private K dependencyKey(ItemHolder<K, V, Ctx, ?> holder, KeyStatusPair<K, V, Ctx> dependency) {
        return dependency.slot() >= 0 ? this.dependencyKey(holder.getKey(), dependency.slot()) : dependency.key();
    }

    /**
     * SuperChunk: adds the dependency ticket of {@code source} for {@code status} on the item at
     * its {@code slot}, and names that item in the source's slot table. The item is the one the
     * source already holds for the slot when it has one (a held ticket keeps an item registered,
     * so no lookup by key), else it is looked up or created. Call under the source's dependency
     * lock.
     *
     * @return whether the item is at {@code status} already
     */
    @SuppressWarnings("unchecked")
    boolean addSlotTicket(ItemHolder<K, V, Ctx, ?> source, int slot, ItemStatus<K, V, Ctx> status) {
        if (this.getUnloadedStatus().equals(status)) {
            throw new IllegalArgumentException("Cannot add ticket to unloaded status");
        }
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICKET_ADD_DEP);
        ItemHolder<K, V, Ctx, UserData> holder = (ItemHolder<K, V, Ctx, UserData>) source.slotHolder(slot);
        if (holder == null) {
            holder = this.recallHolder(source.getKey(), slot);
        }
        final int slotCount = this.dependencySlotCount();
        int slotOfSource = this.oppositeDependencySlot(slot);
        while (true) {
            if (holder == null) {
                holder = this.getOrCreateHolder(this.dependencyKey(source.getKey(), slot));
                this.rememberHolder(holder);
            }
            if (slotOfSource < 0) {
                slotOfSource = this.dependencySlot(holder.getKey(), source.getKey());
                if (slotOfSource < 0) {
                    throw new IllegalStateException("dependency slots are not mutual");
                }
            }
            final int result = holder.addSlotTicket(status, slotOfSource, slotCount, source, slot);
            if (result == ItemHolder.SLOT_TICKET_CLOSED) {
                holder = null; // removed before the ticket could land: the key has a new item, or none
                continue;
            }
            source.setSlotHolder(slot, holder);
            if ((result & ItemHolder.SLOT_TICKET_TICK) != 0 || !SKIP_SETTLED_TICKS) {
                holder.consolidateMarkDirty(this);
            } else if (dev.superchunk.diag.SchedStats.ENABLED) {
                dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICKET_SAME_TARGET);
            }
            return (result & ItemHolder.SLOT_TICKET_REACHED) != 0;
        }
    }

    /** SuperChunk: removes the ticket {@link #addSlotTicket} added on {@code dependency}, the item at {@code slot} of {@code source}. */
    @SuppressWarnings("unchecked")
    void removeSlotTicket(ItemHolder<K, V, Ctx, ?> source, ItemHolder<K, V, Ctx, ?> dependency, int slot, ItemStatus<K, V, Ctx> status) {
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICKET_REMOVE);
        final ItemHolder<K, V, Ctx, UserData> holder = (ItemHolder<K, V, Ctx, UserData>) dependency;
        int slotOfSource = this.oppositeDependencySlot(slot);
        if (slotOfSource < 0) {
            slotOfSource = this.dependencySlot(holder.getKey(), source.getKey());
        }
        if (holder.removeSlotTicket(status, slotOfSource, source) || !SKIP_SETTLED_TICKS) {
            // holder may have been removed at this point, only mark it dirty if it still exists
            holder.tryMarkDirty(this);
        } else if (dev.superchunk.diag.SchedStats.ENABLED) {
            dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICKET_SAME_TARGET);
        }
    }

    protected abstract Ctx makeContext(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> nextStatus, KeyStatusPair<K, V, Ctx>[] dependencies, boolean isUpgrade);

    protected ExceptionHandlingAction handleTransactionException(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> nextStatus, boolean isUpgrade, Throwable throwable) {
        throwable.printStackTrace();
        return ExceptionHandlingAction.MARK_BROKEN;
    }

    protected void handleUnrecoverableException(Throwable throwable) {
    }

    /**
     * Called when an item is created.
     *
     * @implNote This method is called before the item is added to the internal map. Make sure to not access the item from the map.
     *           May get called from any thread.
     * @param holder
     */
    protected void onItemCreation(ItemHolder<K, V, Ctx, UserData> holder) {
    }

    /**
     * Called when an item is deleted.
     *
     * @implNote This method is called when the monitor of the holder is held.
     * @param holder
     */
    protected void onItemRemoval(ItemHolder<K, V, Ctx, UserData> holder) {
    }

    protected void onItemUpgrade(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> statusReached) {
    }

    protected void onItemDowngrade(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> statusReached) {
    }

    void tickHolder0(ItemHolder<K, V, Ctx, UserData> holder) {
        final K key = holder.getKey();
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICK);
        // SuperChunk: an item is removed from the table right after it is closed, under its
        // monitor, and never opened again, so "closed" says the same as looking the key up did
        if (!holder.isOpen()) {
            if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICK_STALE);
            return;
        }
//        holder.sanitizeSetStatus = Thread.currentThread();
        if (holder.isBusy()) {
            if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICK_BUSY);
            tickHandleBusy0(holder);
            return;
        }

        final ItemStatus<K, V, Ctx> current;
        ItemStatus<K, V, Ctx> nextStatus;
        synchronized (holder) {
            if (holder.isBusy()) {
                holder.executeCriticalSectionAndBusy(() -> this.tickHandleBusy0(holder));
                return;
            }
            current = holder.getStatus();
            nextStatus = getNextStatus(current, holder.getTargetStatus());
            Assertions.assertTrue(holder.getStatus() == current);
            holder.validateCompletedFutures(current);
//        holder.sanitizeSetStatus = null;
            if (nextStatus == current) {
                if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(holder.isDependencyDirty() ? dev.superchunk.diag.SchedStats.TICK_CLEANUP : dev.superchunk.diag.SchedStats.TICK_IDLE);
                holder.flushUnloadedStatus(current);
                holder.validateAllFutures();
                if (current.equals(getUnloadedStatus())) {
                    if (holder.isDependencyDirty()) {
                        holder.executeCriticalSectionAndBusy(() -> holder.cleanupDependencies(this));
                        holder.markDirty(this);
                        return;
                    }
                    if (holder.holdsDependency()) {
                        if (holder.isDependencyDirty()) {
                            holder.markDirty(this); // should rarely happen
                            return;
                        }
                        System.err.println(String.format("BUG: %s still holds some dependencies when ready for unloading", holder.getKey()));
                    }
//                    System.out.println("Unloaded: " + key);
                    this.onItemRemoval(holder);
                    holder.release();
                    final long lock = this.itemsLock.writeLock();
                    try {
                        this.items.remove(key);
                    } finally {
                        this.itemsLock.unlockWrite(lock);
                    }
                    return;
                }
                holder.executeCriticalSectionAndBusy(() -> holder.cleanupDependencies(this));
                return;
            }
        }

        Assertions.assertTrue(holder.getStatus() == current);
        if (current.ordinal() < nextStatus.ordinal()) {
            if ((holder.getFlags() & ItemHolder.FLAG_BROKEN) != 0) {
                // This item is broken and will never reach nextStatus. Fail the futures for it and
                // everything above instead of abandoning them, or every waiter parks forever — for
                // SuperChunk that means the server thread inside ServerChunkCache.getChunk until the
                // watchdog fires. See ItemHolder#failPendingFuturesAbove.
                holder.failPendingFuturesAbove(current);
                if (FAIL_STUCK_WAITERS) {
                    final int failed = this.failWaitersBehind(List.of(holder), STUCK_WAITER_NODE_BUDGET);
                    if (failed > 0) {
                        this.onStuckWaitersFailed(failed);
                    }
                }
                return;
            }
//            holder.submitOp(CompletableFuture.runAsync(() -> advanceStatus0(holder, nextStatus, key), getBackgroundExecutor()));
            Assertions.assertTrue(holder.getStatus() == current);
            if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICK_ADVANCE);
            holder.busyRefCounter().incrementRefCount();
            try {
                advanceStatus0(holder, nextStatus, key);
            } finally {
                holder.busyRefCounter().decrementRefCount();
            }
        } else {
            if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICK_DOWNGRADE);
            holder.busyRefCounter().incrementRefCount();
            try {
                if (TRIVIAL_DOWNGRADES && current.downgradeIsTrivial()) {
                    downgradeTrivially(holder, current, nextStatus);
                } else {
                    downgradeStatus0(holder, current, nextStatus, key);
                }
            } finally {
                holder.busyRefCounter().decrementRefCount();
            }
        }
    }

    /**
     * SuperChunk: {@link #downgradeStatus0} for a status whose downgrade does nothing
     * ({@link ItemStatus#downgradeIsTrivial}): the same steps in the same order on the same
     * thread, without the context nothing would read and the stages nothing would wait in.
     * The item is busy for the length of the call (the caller counts it), and the tick it asks
     * for at the end runs after that, as the one after a staged downgrade does.
     */
    private void downgradeTrivially(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> current, ItemStatus<K, V, Ctx> nextStatus) {
        Assertions.assertTrue(holder.getDependencies(current) != null, "No dependencies for downgrade");
        Throwable failure = null;
        try {
            final boolean success = holder.setStatus(nextStatus, false);
            Assertions.assertTrue(success, "setStatus on downgrade failed");
        } catch (Throwable t) {
            failure = t;
        }
        try {
            finishDowngrade(holder, current, nextStatus, failure);
        } catch (Throwable t) {
            t.printStackTrace();
        }
    }

    /** The end of a downgrade from {@code current} that was not cancelled: {@code throwable} is what it failed with, or null. */
    private void finishDowngrade(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> current, ItemStatus<K, V, Ctx> nextStatus, Throwable throwable) {
        final ExceptionHandlingAction action = this.tryHandleTransactionException(holder, nextStatus, false, throwable);
        switch (action) {
            case PROCEED -> {
                releaseDependencies(holder, current);
            }
            case MARK_BROKEN -> {
                holder.setFlag(ItemHolder.FLAG_BROKEN);
                clearDependencies0(holder, current);
            }
        }
        holder.consolidateMarkDirty(this);
        onItemDowngrade(holder, nextStatus);
    }

    private void tickHandleBusy0(ItemHolder<K, V, Ctx, UserData> holder) {
        // this is not protected by any synchronization, data can be unstable here
        final ItemStatus<K, V, Ctx> upgradingStatusTo = holder.upgradingStatusTo();
        final ItemStatus<K, V, Ctx> current = holder.getStatus();
        ItemStatus<K, V, Ctx> nextStatus = getNextStatus(current, holder.getTargetStatus());
        ItemStatus<K, V, Ctx> projectedCurrent = upgradingStatusTo != null ? upgradingStatusTo : current;
        if (projectedCurrent.ordinal() > nextStatus.ordinal()) {
            holder.tryCancelUpgradeAction();
        }
        holder.consolidateMarkDirty(this);
        return;
    }

    private void downgradeStatus0(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> current, ItemStatus<K, V, Ctx> nextStatus, K key) {
        // Downgrade
        final KeyStatusPair<K, V, Ctx>[] dependencies = holder.getDependencies(current);
        Assertions.assertTrue(dependencies != null, "No dependencies for downgrade");

        Cancellable cancellable = new Cancellable();

        AtomicReference<Ctx> contextRef = new AtomicReference<>(null);
        AtomicBoolean hasDowngraded = new AtomicBoolean(false);

        final Completable completable = Completable.defer(() -> {
                    Assertions.assertTrue(holder.isBusy());
                    final Ctx ctx = makeContext(holder, current, dependencies, false);
                    Assertions.assertTrue(ctx != null);
                    contextRef.set(ctx);
                    final Completable stage = current.preDowngradeFromThis(ctx, cancellable);
                    return stage;
                })
                .andThen(Completable.defer(() -> {
                    Assertions.assertTrue(holder.isBusy());

                    final boolean success = holder.setStatus(nextStatus, false);
                    Assertions.assertTrue(success, "setStatus on downgrade failed");

                    hasDowngraded.set(true);

                    final Ctx ctx = contextRef.get();
                    Objects.requireNonNull(ctx);
                    final Completable stage = current.downgradeFromThis(ctx, cancellable);
                    return stage.cache();
                }))
                .doOnEvent((throwable) -> {
                    try {
                        Assertions.assertTrue(holder.isBusy());

                        {
                            Throwable actual = throwable;
                            while (actual instanceof CompletionException ex) actual = ex.getCause();
                            if (cancellable.isCancelled() && actual instanceof CancellationException) {
                                if (hasDowngraded.get()) {
                                    holder.setStatus(current, true);
                                }
                                holder.consolidateMarkDirty(this);
                                return;
                            }
                        }

                        finishDowngrade(holder, current, nextStatus, throwable);
                    } catch (Throwable t) {
                        t.printStackTrace();
                    }
                });

        holder.subscribeOp(completable);
    }

    private void advanceStatus0(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> nextStatus, K key) {
        // Advance
        final KeyStatusPair<K, V, Ctx>[] dependencies = nextStatus.getDependencies(holder);
        final CancellationSignaller dependencyCompletable = getDependencyFuture0(dependencies, holder, nextStatus);
        Cancellable cancellable = new Cancellable();

        CancellationSignaller signaller = new CancellationSignaller(unused -> {
            cancellable.cancel();
            dependencyCompletable.cancel();
        });

        AtomicReference<Ctx> contextRef = new AtomicReference<>(null);

        final Completable completable = Completable.create(emitter -> dependencyCompletable.addListener(throwable -> {
                    if (throwable != null) {
                        emitter.onError(throwable);
                    } else {
                        emitter.onComplete();
                    }
                }))
                .andThen(Completable.defer(() -> {
                    Assertions.assertTrue(holder.isBusy());
                    final Ctx ctx = makeContext(holder, nextStatus, dependencies, false);
                    Assertions.assertTrue(ctx != null);
                    contextRef.set(ctx);
                    final Completable stage = nextStatus.upgradeToThis(ctx, cancellable);
                    return stage.cache();
                }))
                .onErrorResumeNext(throwable -> {
                    try {
                        Assertions.assertTrue(holder.isBusy());

                        {
                            Throwable actual = throwable;
                            while (actual instanceof CompletionException ex) actual = ex.getCause();
                            if (cancellable.isCancelled() && actual instanceof CancellationException) {
                                if (holder.getDependencies(nextStatus) != null) {
                                    releaseDependencies(holder, nextStatus);
                                }
                                try {
                                    signaller.fireComplete(actual);
                                } catch (Throwable t) {
                                    t.printStackTrace();
                                }
                                holder.consolidateMarkDirty(this);
                                return Completable.error(throwable);
                            }
                        }

                        Assertions.assertTrue(holder.getDependencies(nextStatus) != null);

                        final ExceptionHandlingAction action = this.tryHandleTransactionException(holder, nextStatus, true, throwable);
                        switch (action) {
                            case PROCEED -> {
                                return Completable.complete();
                            }
                            case MARK_BROKEN -> {
                                holder.setFlag(ItemHolder.FLAG_BROKEN);
                                clearDependencies0(holder, nextStatus);
                                holder.consolidateMarkDirty(this);
                                return Completable.error(throwable);
                            }
                            default -> {
                                throw new IllegalStateException("Unexpected value: " + action);
                            }
                        }
                    } catch (Throwable t) {
                        t.printStackTrace();
                        if (throwable != null) {
                            throwable.addSuppressed(t);
                            return Completable.error(throwable);
                        } else {
                            return Completable.error(t);
                        }
                    }
                })
                .doOnEvent(throwable -> {
                    try {
                        if (throwable == null) {
                            holder.setStatus(nextStatus, false);
                            rerequestDependencies(holder, nextStatus);
                            holder.consolidateMarkDirty(this);
                            onItemUpgrade(holder, nextStatus);
                        }

                        try {
                            signaller.fireComplete(null);
                        } catch (Throwable t) {
                            t.printStackTrace();
                        }
                    } catch (Throwable t) {
                        try {
                            holder.setFlag(ItemHolder.FLAG_BROKEN);
                            clearDependencies0(holder, nextStatus);
                            holder.consolidateMarkDirty(this);
                        } catch (Throwable t1) {
                            t.addSuppressed(t1);
                        }
                        t.printStackTrace();
                    }
                })
                .andThen(
                        Completable
                                .defer(() -> {
                                    Ctx ctx = contextRef.get();
                                    Assertions.assertTrue(ctx != null);
                                    return nextStatus.postUpgradeToThis(ctx).cache();
                                })
                                .onErrorResumeNext(throwable -> {
                                    final ExceptionHandlingAction action = this.tryHandleTransactionException(holder, nextStatus, true, throwable);
                                    switch (action) {
                                        case PROCEED -> {
                                            return Completable.complete();
                                        }
                                        case MARK_BROKEN -> {
                                            holder.setFlag(ItemHolder.FLAG_BROKEN);
                                            holder.consolidateMarkDirty(this);
                                            holder.executeCriticalSectionAndBusy(() -> {
                                                holder.busyRefCounter().incrementRefCount();
                                                try {
                                                    downgradeStatus0(holder, nextStatus, nextStatus.getPrev(), key);
                                                } finally {
                                                    holder.busyRefCounter().decrementRefCount();
                                                }
                                            });
                                            return Completable.error(throwable);
                                        }
                                        default -> {
                                            throw new IllegalStateException("Unexpected value: " + action);
                                        }
                                    }
                                })
                )
                .onErrorComplete()
                .cache();

        holder.submitUpgradeAction(signaller, nextStatus);
        holder.subscribeOp(completable);
        completable.subscribe(() -> signaller.fireComplete(null), signaller::fireComplete);
        Assertions.assertTrue(holder.isBusy() || (cancellable.isCancelled() || holder.getStatus() == nextStatus));
    }

    private void rerequestDependencies(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> status) { // sync externally
        final KeyStatusPair<K, V, Ctx>[] curDep = holder.getDependencies(status);
        final KeyStatusPair<K, V, Ctx>[] newDep = status.getDependencies(holder);
        final KeyStatusPair<K, V, Ctx>[] toAdd = status.getDependenciesToAdd(holder);
        final KeyStatusPair<K, V, Ctx>[] toRemove = status.getDependenciesToRemove(holder);
        holder.setDependencies(status, null);
        holder.setDependencies(status, newDep);
        holder.addDependencyTickets(this, toAdd, null);
        holder.removeDependencyTickets(this, toRemove);
    }

    public ItemHolder<K, V, Ctx, UserData> getHolder(K key) {
        long stamp = this.itemsLock.tryOptimisticRead();
        if (stamp != 0L) {
            try {
                ItemHolder<K, V, Ctx, UserData> holder = this.items.get(key);
                if (this.itemsLock.validate(stamp)) {
                    return holder;
                }
                // fall through
            } catch (Throwable ignored) {
                // fall through
            }
        }

        stamp = this.itemsLock.readLock();
        try {
            return this.items.get(key);
        } finally {
            this.itemsLock.unlockRead(stamp);
        }
    }

    /** SuperChunk: a copy of every current item (for a full flush save to visit them all). */
    public java.util.List<ItemHolder<K, V, Ctx, UserData>> snapshotHolders() {
        final long stamp = this.itemsLock.readLock();
        try {
            return new java.util.ArrayList<>(this.items.values());
        } finally {
            this.itemsLock.unlockRead(stamp);
        }
    }

    /**
     * SuperChunk: the key of a {@link ItemHolder#FLAG_BROKEN} item that keeps {@code key} from ever
     * reaching {@code wanted}, or {@code null} if none turns up within {@code nodeBudget} items.
     *
     * <p>A broken item never upgrades again ({@code tickHandle0} fails its futures instead), and it
     * cannot unload while a dependent's ticket holds it, so a dependency on it at a status it has not
     * reached is never satisfied: {@code getDependencyFuture0} completes only through ticket
     * callbacks, which fire on upgrade. The dependent is not broken itself, so its futures stay
     * pending with nothing left to complete them. For a chunk whose features step threw, that is the
     * ring of neighbours whose LIGHT step needs it at INITIALIZE_LIGHT: they park at INITIALIZE_LIGHT.
     *
     * <p>Only unsatisfied dependencies of upgrades in flight are followed, and an upgrade in flight
     * is always the next status on the way to what its dependent needs, so a non-null answer means
     * stuck, never merely slow. An item with no upgrade in flight is not followed (the scheduler is
     * about to start one), so a transient state answers null and the caller asks again later.
     */
    public K findBrokenBlocker(K key, ItemStatus<K, V, Ctx> wanted, int nodeBudget) {
        final ItemHolder<K, V, Ctx, UserData> start = this.getHolder(key);
        if (start == null || !start.isOpen() || start.getStatus().ordinal() >= wanted.ordinal()) {
            return null;
        }
        if ((start.getFlags() & ItemHolder.FLAG_BROKEN) != 0) {
            return key;
        }
        final ArrayDeque<ItemHolder<K, V, Ctx, UserData>> queue = new ArrayDeque<>();
        final ObjectOpenHashSet<K> seen = new ObjectOpenHashSet<>();
        queue.add(start);
        seen.add(key);
        ItemHolder<K, V, Ctx, UserData> holder;
        while (nodeBudget-- > 0 && (holder = queue.poll()) != null) {
            final ItemStatus<K, V, Ctx> upgrading = holder.peekUpgradingStatus();
            final KeyStatusPair<K, V, Ctx>[] dependencies = upgrading != null ? holder.peekDependencies(upgrading) : null;
            if (dependencies == null) {
                continue;
            }
            for (KeyStatusPair<K, V, Ctx> dependency : dependencies) {
                final K dependencyKey = this.dependencyKey(holder, dependency);
                final ItemHolder<K, V, Ctx, UserData> other = this.getHolder(dependencyKey);
                if (other == null || !other.isOpen() || other.getStatus().ordinal() >= dependency.status().ordinal()) {
                    continue; // satisfied, or not an item we can reason about
                }
                if ((other.getFlags() & ItemHolder.FLAG_BROKEN) != 0) {
                    return dependencyKey;
                }
                if (seen.add(dependencyKey)) {
                    queue.add(other);
                }
            }
        }
        return null;
    }

    /**
     * SuperChunk: fail the pending futures of every item stuck behind one of {@code seeds} (broken
     * items), as {@code tickHandle0} already does for a broken item itself, and return how many
     * items had a future failed.
     *
     * <p>Those items wait forever otherwise (see {@link #findBrokenBlocker}). The server thread's
     * waits on them end through that walk, but an asynchronous waiter has nothing that polls it.
     * Chunky holds one of its in-flight permits, and a ticket, for every chunk it asked for until
     * that chunk's future completes, so each broken chunk took the neighbours that need it out of
     * Chunky's pool for good, and enough broken chunks stopped a pregeneration where it stood.
     *
     * <p>The walk follows dependency tickets backwards from the seeds. An item is stuck when the
     * dependencies of its upgrade in flight include a broken or stuck item at a status that item has
     * not reached: the test {@link #findBrokenBlocker} makes forwards, so a merely slow item is never
     * failed. Its futures above its status fail with {@link ItemHolder#UNLOADED_EXCEPTION}, which a
     * waiter sees as an unloaded chunk, and its own dependents are visited in turn. Items that start
     * waiting later are found by the next walk: {@code tickHandle0} runs one when a broken item's
     * tickets change, and {@link #failWaitersBehindBroken} is meant to be called periodically.
     */
    int failWaitersBehind(Collection<ItemHolder<K, V, Ctx, UserData>> seeds, int nodeBudget) {
        final ArrayDeque<ItemHolder<K, V, Ctx, UserData>> queue = new ArrayDeque<>(seeds);
        final ObjectOpenHashSet<K> stuck = new ObjectOpenHashSet<>();
        for (ItemHolder<K, V, Ctx, UserData> seed : seeds) {
            stuck.add(seed.getKey());
        }
        int failed = 0;
        ItemHolder<K, V, Ctx, UserData> blocker;
        while (nodeBudget-- > 0 && (blocker = queue.poll()) != null) {
            final ItemStatus<K, V, Ctx>[] statuses = blocker.getStatus().getAllStatuses();
            for (int s = blocker.getStatus().ordinal() + 1; s < statuses.length; s++) {
                for (ItemTicket<K, V, Ctx> ticket : blocker.peekTicketsForStatus(statuses[s])) {
                    if (ticket.getType() != ItemTicket.TicketType.DEPENDENCY) {
                        continue;
                    }
                    @SuppressWarnings("unchecked") final K key = (K) ticket.getSource();
                    if (this.failWaiter(key, blocker, stuck, queue)) {
                        failed++;
                    }
                }
                // the dependency tickets kept by slot: the slot says whose each one is
                for (int slot : blocker.peekSlotTicketSources(statuses[s])) {
                    if (this.failWaiter(this.dependencyKey(blocker.getKey(), slot), blocker, stuck, queue)) {
                        failed++;
                    }
                }
            }
        }
        return failed;
    }

    /**
     * One step of {@link #failWaitersBehind}: {@code key} holds a dependency ticket on
     * {@code blocker}. If it is stuck behind it, fails its pending futures and queues it.
     *
     * @return whether a future was failed
     */
    private boolean failWaiter(K key, ItemHolder<K, V, Ctx, UserData> blocker, ObjectOpenHashSet<K> stuck,
                               ArrayDeque<ItemHolder<K, V, Ctx, UserData>> queue) {
        if (stuck.contains(key)) {
            return false;
        }
        final ItemHolder<K, V, Ctx, UserData> waiter = this.getHolder(key);
        if (waiter == null || !waiter.isOpen() || (waiter.getFlags() & ItemHolder.FLAG_BROKEN) != 0
                || !this.waitsOn(waiter, blocker)) {
            return false;
        }
        stuck.add(key);
        queue.add(waiter);
        return waiter.failPendingFuturesAbove(waiter.getStatus()) > 0;
    }

    /** Whether {@code waiter}'s upgrade in flight needs {@code blocker} at a status it has not reached. */
    private boolean waitsOn(ItemHolder<K, V, Ctx, ?> waiter, ItemHolder<K, V, Ctx, ?> blocker) {
        final ItemStatus<K, V, Ctx> upgrading = waiter.peekUpgradingStatus();
        final KeyStatusPair<K, V, Ctx>[] dependencies = upgrading != null ? waiter.peekDependencies(upgrading) : null;
        if (dependencies == null) {
            return false;
        }
        for (KeyStatusPair<K, V, Ctx> dependency : dependencies) {
            if (this.dependencyKey(waiter, dependency).equals(blocker.getKey())
                    && blocker.getStatus().ordinal() < dependency.status().ordinal()) {
                return true;
            }
        }
        return false;
    }

    /** SuperChunk: {@link #failWaitersBehind} from every broken item of this scheduler. */
    public int failWaitersBehindBroken() {
        if (!FAIL_STUCK_WAITERS || ItemHolder.brokenItemCount() == 0) {
            return 0;
        }
        final ArrayList<ItemHolder<K, V, Ctx, UserData>> broken = new ArrayList<>();
        final long stamp = this.itemsLock.readLock();
        try {
            for (ItemHolder<K, V, Ctx, UserData> holder : this.items.values()) {
                if ((holder.getFlags() & ItemHolder.FLAG_BROKEN) != 0) {
                    broken.add(holder);
                }
            }
        } finally {
            this.itemsLock.unlockRead(stamp);
        }
        final int failed = broken.isEmpty() ? 0 : this.failWaitersBehind(broken, STUCK_WAITER_NODE_BUDGET);
        if (failed > 0) {
            this.onStuckWaitersFailed(failed);
        }
        return failed;
    }

    /** SuperChunk: {@link #failWaitersBehind} failed the futures of {@code count} items. */
    protected void onStuckWaitersFailed(int count) {
    }

    private ItemHolder<K, V, Ctx, UserData> getOrCreateHolder(K key) {
        final ItemHolder<K, V, Ctx, UserData> holder = getHolder(key);
        if (holder != null) {
            return holder;
        }
        final long lock = this.itemsLock.writeLock();
        try {
            return this.items.computeIfAbsent(key, this::createHolder);
        } finally {
            this.itemsLock.unlockWrite(lock);
        }
    }

    public int itemCount() {
        VarHandle.acquireFence();
        return this.items.size();
    }

    protected void wakeUp() {
    }

    private CancellationSignaller getDependencyFuture0(KeyStatusPair<K, V, Ctx>[] dependencies, ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> nextStatus) {
        final int size = dependencies.length;
        holder.setDependencies(nextStatus, dependencies);
        if (size == 0) {
            return CancellationSignaller.COMPLETED;
        }

        // SuperChunk: the wait is one object the item counts down under its dependency lock, which
        // also decides between the last dependency arriving and a cancel (it used to be a counter,
        // a flag and one callback run per dependency).
        final ItemHolder.DependencyWait wait = new ItemHolder.DependencyWait();
        final CancellationSignaller signaller = new CancellationSignaller(signaller1 -> {
            if (holder.endDependencyWait(wait)) {
                releaseDependencies(holder, nextStatus);
                signaller1.fireComplete(new CancellationException());
            }
        });
        wait.onAllSatisfied = () -> holder.getCriticalSectionExecutor().execute(() -> signaller.fireComplete(null));
        try {
            holder.addDependencyTickets(this, dependencies, wait);
        } catch (Throwable t) {
            signaller.fireComplete(t);
        }
        return signaller;
    }

    public ItemHolder<K, V, Ctx, UserData> addTicket(K key, ItemStatus<K, V, Ctx> targetStatus, Runnable callback) {
        return this.addTicket(key, key, targetStatus, callback);
    }

    public ItemHolder<K, V, Ctx, UserData> addTicket(K key, Object source, ItemStatus<K, V, Ctx> targetStatus, Runnable callback) {
        return this.addTicket(key, ItemTicket.TicketType.EXTERNAL, source, targetStatus, callback);
    }

    public ItemHolder<K, V, Ctx, UserData> addTicket(K key, ItemTicket.TicketType type, Object source, ItemStatus<K, V, Ctx> targetStatus, Runnable callback) {
        return this.addTicket0(key, new ItemTicket<>(type, source, targetStatus, callback));
    }

    private ItemHolder<K, V, Ctx, UserData> addTicket0(K key, ItemTicket<K, V, Ctx> ticket) {
        if (this.getUnloadedStatus().equals(ticket.getTargetStatus())) {
            throw new IllegalArgumentException("Cannot add ticket to unloaded status");
        }
        try {
            while (true) {
                ItemHolder<K, V, Ctx, UserData> holder = this.getOrCreateHolder(key);

                synchronized (holder) {
                    if (!holder.isOpen()) {
                        // holder got removed before we had chance to add a ticket to it, retry
//                        System.out.println(String.format("Retrying addTicket0(%s, %s)", key, ticket));
                        continue;
                    }
                    holder.busyRefCounter().incrementRefCount();
                }
                try {
                    if (dev.superchunk.diag.SchedStats.ENABLED) {
                        dev.superchunk.diag.SchedStats.count(ticket.getType() == ItemTicket.TicketType.DEPENDENCY ? dev.superchunk.diag.SchedStats.TICKET_ADD_DEP : dev.superchunk.diag.SchedStats.TICKET_ADD_EXT);
                    }
                    if (holder.addTicket(ticket) || !SKIP_SETTLED_TICKS) {
                        holder.consolidateMarkDirty(this);
                    } else if (dev.superchunk.diag.SchedStats.ENABLED) {
                        dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICKET_SAME_TARGET);
                    }
                } finally {
                    holder.busyRefCounter().decrementRefCount();
                }
                return holder;
            }
        } catch (Throwable t) {
            t.printStackTrace();
            throw new RuntimeException(t);
        }
    }

    private ItemHolder<K, V, Ctx, UserData> createHolder(K k) {
        final ItemHolder<K, V, Ctx, UserData> holder1 = new ItemHolder<>(this.getUnloadedStatus(), k, this.objectFactory, this.getBackgroundExecutor());
        this.onItemCreation(holder1);
        VarHandle.fullFence();
        return holder1;
    }

    public void removeTicket(K key, ItemStatus<K, V, Ctx> targetStatus) {
        this.removeTicket(key, ItemTicket.TicketType.EXTERNAL, key, targetStatus);
    }

    public void removeTicket(K key, ItemTicket.TicketType type, Object source, ItemStatus<K, V, Ctx> targetStatus) {
        ItemHolder<K, V, Ctx, UserData> holder = this.getHolder(key);
        if (holder == null) {
            throw new IllegalStateException("No such item");
        }
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICKET_REMOVE);
        if (holder.removeTicket(new ItemTicket<>(type, source, targetStatus, null)) || !SKIP_SETTLED_TICKS) {
            // holder may have been removed at this point, only mark it dirty if it still exists
            holder.tryMarkDirty(this);
        } else if (dev.superchunk.diag.SchedStats.ENABLED) {
            dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.TICKET_SAME_TARGET);
        }
    }

    private ItemStatus<K, V, Ctx> getNextStatus(ItemStatus<K, V, Ctx> current, ItemStatus<K, V, Ctx> target) {
        Assertions.assertTrue(target != null);
        final int compare = Integer.compare(current.ordinal(), target.ordinal());
        if (compare < 0) {
            return current.getNext();
        } else if (compare == 0) {
            return current;
        } else {
            return current.getPrev();
        }
    }

    private ExceptionHandlingAction tryHandleTransactionException(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> nextStatus, boolean isUpgrade, Throwable throwable) {
        if (throwable == null) { // no exception to handle
            return ExceptionHandlingAction.PROCEED;
        }
        try {
            return this.handleTransactionException(holder, nextStatus, isUpgrade, throwable);
        } catch (Throwable t) {
            t.printStackTrace();
            return ExceptionHandlingAction.MARK_BROKEN;
        }
    }

    private void clearDependencies0(final ItemHolder<K, V, Ctx, UserData> holder, final ItemStatus<K, V, Ctx> fromStatus) { // sync externally
        for (int i = fromStatus.ordinal(); i > 0; i--) {
            final ItemStatus<K, V, Ctx> status = this.getUnloadedStatus().getAllStatuses()[i];
            this.releaseDependencies(holder, status);
            holder.setDependencies(status, new KeyStatusPair[0]);
        }
    }

    private void releaseDependencies(ItemHolder<K, V, Ctx, UserData> holder, ItemStatus<K, V, Ctx> status) {
        final KeyStatusPair<K, V, Ctx>[] dependencies = holder.getDependencies(status);
        holder.removeDependencyTickets(this, dependencies);
        holder.setDependencies(status, null);
    }

}
