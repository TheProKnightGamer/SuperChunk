package dev.superchunk.com.ishland.flowsched.scheduler;

import dev.superchunk.com.ishland.flowsched.structs.OneTaskAtATimeExecutor;
import dev.superchunk.com.ishland.flowsched.util.Assertions;
import io.reactivex.rxjava3.core.Completable;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;
import it.unimi.dsi.fastutil.Pair;
import it.unimi.dsi.fastutil.objects.Object2ReferenceLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ReferenceMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.ObjectBidirectionalIterator;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerFieldUpdater;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

public class ItemHolder<K, V, Ctx, UserData> {

    private static final VarHandle FUTURES_HANDLE = MethodHandles.arrayElementVarHandle(CompletableFuture[].class);
    private static final AtomicIntegerFieldUpdater<ItemHolder> ACTIONS_IN_FLIGHT_UPDATER =
            AtomicIntegerFieldUpdater.newUpdater(ItemHolder.class, "actionsInFlight");
    private static final AtomicIntegerFieldUpdater<ItemHolder> SCHEDULED_DIRTY_UPDATER =
            AtomicIntegerFieldUpdater.newUpdater(ItemHolder.class, "scheduledDirty");

    public static final IllegalStateException UNLOADED_EXCEPTION = new IllegalStateException("Not loaded");
    private static final CompletableFuture<Void> UNLOADED_FUTURE = CompletableFuture.failedFuture(UNLOADED_EXCEPTION);
    private static final CompletableFuture<Void> COMPLETED_VOID_FUTURE = CompletableFuture.completedFuture(null);

    @SuppressWarnings("PointlessBitwiseExpression")
    public static final int FLAG_REMOVED = 1 << 0;
    /**
     * Indicates the holder have been marked broken
     * If set, the holder:
     * - will not be allowed to be upgraded any further
     * - will still be allowed to be downgraded, but operations to it should be careful
     */
    public static final int FLAG_BROKEN = 1 << 1;
    /**
     * Indicates the holder have at least one failed transactions and proceeded to retry
     */
    public static final int FLAG_HAVE_RETRIED = 1 << 2;

    private final K key;
    private final ItemStatus<K, V, Ctx> unloadedStatus;
    private final AtomicReference<V> item = new AtomicReference<>();
    private final AtomicReference<UserData> userData = new AtomicReference<>();
    private final BusyRefCounter busyRefCounter = new BusyRefCounter();
    private final AtomicReference<Pair<CancellationSignaller, ItemStatus<K, V, Ctx>>> runningUpgradeAction = new AtomicReference<>();
    private final TicketSet<K, V, Ctx> tickets;
    private volatile ItemStatus<K, V, Ctx> status = null;
//    private final List<Pair<ItemStatus<K, V, Ctx>, Long>> statusHistory = ReferenceLists.synchronize(new ReferenceArrayList<>());
    private final KeyStatusPair<K, V, Ctx>[][] requestedDependencies;
    private final CompletableFuture<Void>[] futures;
    /** SuperChunk: a field of the item instead of a counter object of its own: it is read on every ticket change. */
    private volatile int flags = 0;
    private static final AtomicIntegerFieldUpdater<ItemHolder> FLAGS_UPDATER =
            AtomicIntegerFieldUpdater.newUpdater(ItemHolder.class, "flags");
    /**
     * SuperChunk: a value of the scheduler owner's choosing that identifies the key (the chunk
     * system: the packed position), set before the item is published, so that a guess at which
     * item a key has can be checked without reading the key object.
     */
    private long keyTag;

    public long keyTag() {
        return this.keyTag;
    }

    public void setKeyTag(long keyTag) {
        this.keyTag = keyTag;
    }
    private volatile int scheduledDirty = 0; // meant to be used as a boolean
    /** SuperChunk: upgrades and downgrades subscribed and not finished ({@link #subscribeOp}); above zero the item is busy. */
    private volatile int actionsInFlight = 0;
    /** SuperChunk: work given to {@link #submitOp} (a save, say) and not finished. */
    private volatile int submittedOps = 0;
    private static final AtomicIntegerFieldUpdater<ItemHolder> SUBMITTED_OPS_UPDATER =
            AtomicIntegerFieldUpdater.newUpdater(ItemHolder.class, "submittedOps");
    /** SuperChunk: what {@link #getQuietFuture} handed out and nothing has completed yet, else null. */
    private final AtomicReference<CompletableFuture<Void>> quietFuture = new AtomicReference<>();
    private final OneTaskAtATimeExecutor criticalSectionExecutor;
    private final Scheduler criticalSectionScheduler;
    private final Object2ReferenceLinkedOpenHashMap<K, DependencyInfo> dependencyInfos = new Object2ReferenceLinkedOpenHashMap<>() {
        @Override
        protected void rehash(int newN) {
            if (n < newN) {
                super.rehash(newN);
            }
        }
    };
    private boolean dependencyDirty = false;

    // ---- SuperChunk: dependencies kept by slot (see #addDependencyTickets). Guarded by dependencyInfos. ----
    /** In a {@link #slotRefs} byte: 0 for no ticket, else one more than the statuses of this item that need the dependency. */
    private static final int REF_COUNT = 0x3f;
    /** In a {@link #slotRefs} byte: the upgrade in flight ({@link #dependencyWait}) counts on this dependency reaching the status. */
    private static final int REF_WAITED = 0x40;
    /** In a {@link #slotRefs} byte: the dependency was below the status when the ticket was added and has not reported since. */
    private static final int REF_PENDING = 0x80;
    /** By status ordinal, then by slot less {@link #slotBase}: this item's ticket on that dependency for that status. */
    private byte[][] slotRefs;
    /** By slot less {@link #slotBase}: the item the tickets of that slot are on; null without a ticket. */
    private ItemHolder<K, V, Ctx, ?>[] slotHolders;
    /** The first slot the arrays cover: an item that only keeps near dependencies keeps short arrays. */
    private int slotBase;
    /** Tickets held by slot, and how many of them no status needs any more (they go at the next cleanup). */
    private int slotTickets;
    private int slotUnreferenced;
    /** Counts the cleanups that gave a slot ticket back; {@link #dependencyView} is from the current one. */
    private int slotEpoch;
    private Object dependencyView;
    /**
     * The wait of the upgrade in flight while some dependency it counts on is pending, else null.
     * Written under the dependency lock; volatile for {@link #isQuiet}, which reads it without.
     */
    private volatile DependencyWait dependencyWait;

    /** SuperChunk: an upgrade waiting for its dependencies. Fields are guarded by the item's dependency lock. */
    static final class DependencyWait {
        Runnable onAllSatisfied;
        int remaining;
        boolean ended;
    }

    static final int SLOT_TICKET_CLOSED = -1;
    static final int SLOT_TICKET_TICK = 1;
    static final int SLOT_TICKET_REACHED = 2;

    ItemHolder(ItemStatus<K, V, Ctx> initialStatus, K key, ObjectFactory objectFactory, Executor backgroundExecutor) {
        this.unloadedStatus = Objects.requireNonNull(initialStatus);
        this.status = this.unloadedStatus;
        this.key = Objects.requireNonNull(key);
        this.tickets = new TicketSet<>(this.unloadedStatus, objectFactory);

        ItemStatus<K, V, Ctx>[] allStatuses = initialStatus.getAllStatuses();
        this.futures = new CompletableFuture[allStatuses.length];
        this.requestedDependencies = new KeyStatusPair[allStatuses.length][];
        for (int i = 0, allStatusesLength = allStatuses.length; i < allStatusesLength; i++) {
            this.futures[i] = UNLOADED_FUTURE;
            this.requestedDependencies[i] = null;
        }
        this.criticalSectionExecutor = new OneTaskAtATimeExecutor(new ConcurrentLinkedQueue<>(), backgroundExecutor);
        this.criticalSectionScheduler = Schedulers.from(this.criticalSectionExecutor);
        VarHandle.fullFence();
    }

    /**
     * Not thread-safe, protect with statusMutex
     */
    private void createFutures() {
        final ItemStatus<K, V, Ctx> targetStatus = this.getTargetStatus();
        for (int i = this.unloadedStatus.ordinal() + 1; i <= targetStatus.ordinal(); i++) {
            this.futures[i] = this.futures[i] == UNLOADED_FUTURE ? new CompletableFuture<>() : this.futures[i];
        }
    }

    /**
     * Get the target status of this item.
     *
     * @return the target status of this item, or null if no ticket is present
     */
    public ItemStatus<K, V, Ctx> getTargetStatus() {
        synchronized (this) {
            return this.tickets.getTargetStatus();
        }
    }

    public ItemStatus<K, V, Ctx> getStatus() {
        return this.status;
    }

    public synchronized boolean isBusy() {
        assertOpen();
        return busyRefCounter.isBusy();
    }

    public ItemStatus<K, V, Ctx> upgradingStatusTo() {
        assertOpen();
        final Pair<CancellationSignaller, ItemStatus<K, V, Ctx>> pair = this.runningUpgradeAction.get();
        return pair != null ? pair.right() : null;
    }

    /**
     * {@link #upgradingStatusTo()} and {@link #getDependencies} without the open check, for
     * {@link StatusAdvancingScheduler#findBrokenBlocker}, which reads holders it does not own and
     * must not print an assertion trace when one closes under it.
     */
    ItemStatus<K, V, Ctx> peekUpgradingStatus() {
        final Pair<CancellationSignaller, ItemStatus<K, V, Ctx>> pair = this.runningUpgradeAction.get();
        return pair != null ? pair.right() : null;
    }

    synchronized KeyStatusPair<K, V, Ctx>[] peekDependencies(ItemStatus<K, V, Ctx> status) {
        return this.requestedDependencies[status.ordinal()];
    }

    /** SuperChunk: the tickets asking for {@code status} (a concurrent set), for {@link StatusAdvancingScheduler#failWaitersBehind}. */
    Set<ItemTicket<K, V, Ctx>> peekTicketsForStatus(ItemStatus<K, V, Ctx> status) {
        return this.tickets.getTicketsForStatus(status);
    }

    /**
     * Adds a ticket.
     *
     * @return whether this item needs a tick for it. SuperChunk: it does not when the change left
     * the target status where it was and the item either is at that status already or is in the
     * middle of an upgrade or downgrade (see {@link StatusAdvancingScheduler#SKIP_SETTLED_TICKS}).
     */
    public boolean addTicket(ItemTicket<K, V, Ctx> ticket) {
        assertOpen();
        final boolean add = this.tickets.checkAdd(ticket);
        if (!add) {
            throw new IllegalStateException("Ticket already exists");
        }

        boolean needConsumption;
        final boolean settled;
        synchronized (this) {
            final ItemStatus<K, V, Ctx> targetBefore = this.tickets.getTargetStatus();
            this.tickets.addUnchecked(ticket);
            createFutures();
            final ItemStatus<K, V, Ctx> status = this.getStatus();
            needConsumption = ticket.getTargetStatus().ordinal() <= status.ordinal();
            settled = this.tickets.getTargetStatus() == targetBefore
                    && (status == targetBefore || this.actionsInFlight > 0);
        }

        if (needConsumption) {
            ticket.consumeCallback();
        }
        this.validateRequestedFutures(ticket.getTargetStatus());
        return !settled || (this.getFlags() & FLAG_BROKEN) != 0;
    }

    /**
     * Removes a ticket.
     *
     * @return whether this item needs a tick for it (see {@link #addTicket}).
     */
    public boolean removeTicket(ItemTicket<K, V, Ctx> ticket) {
        assertOpen();
        final boolean remove = this.tickets.checkRemove(ticket);
        if (!remove) {
            throw new IllegalStateException("Ticket does not exist");
        }
        final boolean settled;
        synchronized (this) {
            final ItemStatus<K, V, Ctx> targetBefore = this.tickets.getTargetStatus();
            this.tickets.removeUnchecked(ticket);
            settled = this.tickets.getTargetStatus() == targetBefore
                    && (this.getStatus() == targetBefore || this.actionsInFlight > 0);
        }
        return !settled || (this.getFlags() & FLAG_BROKEN) != 0;
    }

    /**
     * SuperChunk: adds the dependency ticket of {@code source}, which keeps this item by slot.
     * {@code slot} is the slot {@code source} has here, {@code slotInSource} the one this item has
     * there. The ticket is a bit in a table instead of an object in a concurrent set, and the
     * whole change is made under this item's monitor: no item can be removed between the check
     * that it is open and the ticket landing, so there is no busy count to take and give back.
     *
     * @return {@link #SLOT_TICKET_CLOSED} when this item was removed (look the key up again), else
     * {@link #SLOT_TICKET_REACHED} when the status is reached already (otherwise {@code source}
     * hears of it through {@link #slotDependencyReached}), plus {@link #SLOT_TICKET_TICK} when
     * this item needs a tick for the ticket (see {@link #addTicket})
     */
    int addSlotTicket(ItemStatus<K, V, Ctx> status, int slot, int slotCount, ItemHolder<K, V, Ctx, ?> source, int slotInSource) {
        final int ordinal = status.ordinal();
        final boolean reached;
        final boolean settled;
        synchronized (this) {
            if (!this.isOpen()) {
                return SLOT_TICKET_CLOSED;
            }
            final int targetBefore = this.tickets.targetOrdinal();
            if (!this.tickets.addSlot(ordinal, slot, slotCount)) {
                throw new IllegalStateException("Ticket already exists");
            }
            final int targetAfter = this.tickets.targetOrdinal();
            if (targetAfter != targetBefore) {
                // every status up to the old target has its future already (validateAllFutures)
                createFutures();
            }
            final int current = this.getStatus().ordinal();
            reached = ordinal <= current;
            if (!reached) {
                this.tickets.addWaiting(ordinal, source, slotInSource);
            }
            settled = targetAfter == targetBefore && (current == targetBefore || this.actionsInFlight > 0);
        }
        return (reached ? SLOT_TICKET_REACHED : 0)
                | (!settled || (this.getFlags() & FLAG_BROKEN) != 0 ? SLOT_TICKET_TICK : 0);
    }

    /**
     * SuperChunk: removes the ticket {@link #addSlotTicket} added.
     *
     * @return whether this item needs a tick for it (see {@link #addTicket})
     */
    boolean removeSlotTicket(ItemStatus<K, V, Ctx> status, int slot, ItemHolder<K, V, Ctx, ?> source) {
        assertOpen();
        final int ordinal = status.ordinal();
        final boolean settled;
        synchronized (this) {
            final int targetBefore = this.tickets.targetOrdinal();
            if (!this.tickets.removeSlot(ordinal, slot)) {
                throw new IllegalStateException("Ticket does not exist");
            }
            this.tickets.removeWaiting(ordinal, source);
            settled = this.tickets.targetOrdinal() == targetBefore
                    && (this.getStatus().ordinal() == targetBefore || this.actionsInFlight > 0);
        }
        return !settled || (this.getFlags() & FLAG_BROKEN) != 0;
    }

    /** SuperChunk: the slots whose items hold a dependency ticket for {@code status} here (a copy). */
    int[] peekSlotTicketSources(ItemStatus<K, V, Ctx> status) {
        synchronized (this) {
            return this.tickets.slotSources(status.ordinal());
        }
    }

    public void submitOp(CompletionStage<Void> op) {
        assertOpen();
//        this.opFuture.set(opFuture.get().thenCombine(op, (a, b) -> null).handle((o, throwable) -> null));
//        this.opFuture.getAndUpdate(future -> future.thenCombine(op, (a, b) -> null).handle((o, throwable) -> null));
        SUBMITTED_OPS_UPDATER.incrementAndGet(this);
        this.busyRefCounter.incrementRefCount();
        op.whenComplete((unused, throwable) -> {
            SUBMITTED_OPS_UPDATER.decrementAndGet(this);
            this.busyRefCounter.decrementRefCount();
            this.completeQuietFuture(); // the item may be waiting for its dependencies meanwhile
        });
    }

    public void subscribeOp(Completable op) {
        assertOpen();
        ACTIONS_IN_FLIGHT_UPDATER.incrementAndGet(this);
        this.busyRefCounter.incrementRefCount();
        op.onErrorComplete().subscribe(() -> {
            // counted down before the item stops being busy: while it is above zero a tick finds
            // the item busy and re-arms itself (StatusAdvancingScheduler#tickHandleBusy0)
            ACTIONS_IN_FLIGHT_UPDATER.decrementAndGet(this);
            this.busyRefCounter.decrementRefCount();
        });
    }

    BusyRefCounter busyRefCounter() {
        return this.busyRefCounter;
    }

    public void submitUpgradeAction(CancellationSignaller signaller, ItemStatus<K, V, Ctx> status) {
        assertOpen();
        final boolean success = this.runningUpgradeAction.compareAndSet(null, Pair.of(signaller, status));
        Assertions.assertTrue(success, "Only one action can happen at a time");
        signaller.addListener(unused -> this.runningUpgradeAction.set(null));
    }

    public void tryCancelUpgradeAction() {
        assertOpen();
        final Pair<CancellationSignaller, ItemStatus<K, V, Ctx>> signaller = this.runningUpgradeAction.get();
        if (signaller != null) {
            signaller.left().cancel();
        }
    }

    public CompletableFuture<Void> getOpFuture() { // best-effort
        assertOpen();
        if (!this.busyRefCounter.isBusy()) {
            return COMPLETED_VOID_FUTURE;
        }
        CompletableFuture<Void> future = new CompletableFuture<>();
        this.busyRefCounter.addListener(() -> future.complete(null));
        return future;
    }

    /**
     * SuperChunk: whether nothing works on this item: it is idle, or all it does is wait for the
     * dependencies of its next upgrade. {@link #isBusy} is true for the whole of such a wait, and
     * next to a broken item the wait has no end (see {@link StatusAdvancingScheduler#findBrokenBlocker}),
     * so what only needs the item left alone, as a save does, must ask this instead.
     */
    public boolean isQuiet() {
        return !this.busyRefCounter.isBusy() || (this.dependencyWait != null && this.submittedOps == 0);
    }

    /**
     * SuperChunk: completes when this item is {@link #isQuiet() quiet}. It is done already, and the
     * same instance every time, while the item is quiet; otherwise every caller shares one future.
     */
    public CompletableFuture<Void> getQuietFuture() { // best-effort
        assertOpen();
        if (this.isQuiet()) {
            return COMPLETED_VOID_FUTURE;
        }
        CompletableFuture<Void> future = this.quietFuture.get();
        while (future == null) {
            final CompletableFuture<Void> created = new CompletableFuture<>();
            if (this.quietFuture.compareAndSet(null, created)) {
                this.busyRefCounter.addListener(this::completeQuietFuture);
                future = created;
            } else {
                future = this.quietFuture.get();
            }
        }
        // the item may have turned quiet before the future was there to be found
        this.completeQuietFuture();
        return future;
    }

    /** Called wherever the item may have turned quiet, holding none of its locks. */
    private void completeQuietFuture() {
        if (this.quietFuture.get() != null && this.isQuiet()) {
            final CompletableFuture<Void> future = this.quietFuture.getAndSet(null);
            if (future != null) {
                future.complete(null);
            }
        }
    }

    public void submitOpListener(Runnable runnable) {
        assertOpen();
        this.busyRefCounter.addListener(runnable);
    }

    public void consolidateMarkDirty(StatusAdvancingScheduler<K, V, Ctx, UserData> scheduler) {
        assertOpen();
        this.busyRefCounter.addListenerOnce(this.dirtyTasks(scheduler).markDirty);
    }

    /**
     * SuperChunk: the two tasks every tick of this item needs, made once. They capture only the
     * item and its scheduler, yet each mark and each tick used to make a new pair.
     */
    private final class DirtyTasks {
        final StatusAdvancingScheduler<K, V, Ctx, UserData> scheduler;
        final Runnable markDirty;
        final Runnable tick;

        DirtyTasks(StatusAdvancingScheduler<K, V, Ctx, UserData> scheduler) {
            this.scheduler = scheduler;
            this.markDirty = () -> ItemHolder.this.markDirty(scheduler);
            this.tick = () -> {
                SCHEDULED_DIRTY_UPDATER.set(ItemHolder.this, 0);
                scheduler.tickHolder0(ItemHolder.this);
            };
        }
    }

    /** Written once per scheduler in practice; a racing first use makes a second, equal pair. */
    private DirtyTasks dirtyTasks;

    private DirtyTasks dirtyTasks(StatusAdvancingScheduler<K, V, Ctx, UserData> scheduler) {
        DirtyTasks tasks = this.dirtyTasks;
        if (tasks == null || tasks.scheduler != scheduler) {
            this.dirtyTasks = tasks = new DirtyTasks(scheduler);
        }
        return tasks;
    }

    public Executor getCriticalSectionExecutor() {
        assertOpen();
        return this.criticalSectionExecutor;
    }

    public Scheduler getCriticalSectionScheduler() {
        assertOpen();
        return this.criticalSectionScheduler;
    }

    public void executeCriticalSectionAndBusy(Runnable command) {
        assertOpen();
        this.busyRefCounter().incrementRefCount();
        this.getCriticalSectionExecutor().execute(() -> {
            try {
                command.run();
            } finally {
                this.busyRefCounter().decrementRefCount();
            }
        });
    }

    public void markDirty(StatusAdvancingScheduler<K, V, Ctx, UserData> scheduler) {
        assertOpen();
        markDirty0(scheduler);
    }

    public boolean tryMarkDirty(StatusAdvancingScheduler<K, V, Ctx, UserData> scheduler) {
        if (!isOpen()) return false;
        markDirty0(scheduler);
        return true;
    }

    private void markDirty0(StatusAdvancingScheduler<K, V, Ctx, UserData> scheduler) {
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.MARK_DIRTY);
        if (SCHEDULED_DIRTY_UPDATER.compareAndSet(this, 0, 1)) {
            if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.MARK_DIRTY_SCHEDULED);
            this.criticalSectionExecutor.execute(this.dirtyTasks(scheduler).tick);
        }
    }

    public boolean setStatus(ItemStatus<K, V, Ctx> status, boolean isCancellation) {
        assertOpen();
        ItemTicket<K, V, Ctx>[] ticketsToFire = null;
        CompletableFuture<Void> futureToFire = null;
        TicketSet.SlotWaiting waiting = null;
        synchronized (this) {
            final ItemStatus<K, V, Ctx> prevStatus = this.getStatus();
            Assertions.assertTrue(status != prevStatus, "duplicate setStatus call");
//            this.statusHistory.add(Pair.of(status, System.currentTimeMillis()));
            final int compare = Integer.compare(status.ordinal(), prevStatus.ordinal());
            if (compare < 0) { // status downgrade
                Assertions.assertTrue(prevStatus.getPrev() == status, "Invalid status downgrade");

//                if (this.getTargetStatus().ordinal() > status.ordinal()) {
//                    return false;
//                }

                this.status = status;

                // reinit higher futures because downgraded, and deinit futures higher than target status
                // already protected by statusMutex
                final ItemStatus<K, V, Ctx> targetStatus = this.getTargetStatus();
                for (int i = prevStatus.ordinal(); i < this.futures.length; i ++) {
                    if (i > targetStatus.ordinal()) {
                        this.futures[i].completeExceptionally(UNLOADED_EXCEPTION);
                        this.futures[i] = UNLOADED_FUTURE;
                    } else {
                        this.futures[i] = this.futures[i].isDone() ? new CompletableFuture<>() : this.futures[i];
                    }
                }
            } else if (compare > 0) { // status upgrade
                Assertions.assertTrue(prevStatus.getNext() == status, "Invalid status upgrade");

                this.status = status;

                // already protected by statusMutex
                CompletableFuture<Void> future = this.futures[status.ordinal()];
                if (future != UNLOADED_FUTURE && future.isCompletedExceptionally()) {
                    // SuperChunk: failed while this item was stuck behind a broken one
                    // (StatusAdvancingScheduler#failWaitersBehind). Its upgrade cannot finish while
                    // that holds, so reaching the status means the wait was cancelled and redone in
                    // between: give later waiters a future that succeeds.
                    future = this.futures[status.ordinal()] = new CompletableFuture<>();
                }

                if (!isCancellation) {
                    Assertions.assertTrue(future != UNLOADED_FUTURE);
                    Assertions.assertTrue(!future.isDone());
                }
                futureToFire = future;
                final Set<ItemTicket<K, V, Ctx>> ticketsForStatus = this.tickets.getTicketsForStatus(status);
                if (!ticketsForStatus.isEmpty()) {
                    ticketsToFire = ticketsForStatus.toArray(ItemTicket[]::new);
                }
                waiting = this.tickets.takeWaiting(status.ordinal());
            }
        }
        if (ticketsToFire != null) {
            for (ItemTicket<K, V, Ctx> ticket : ticketsToFire) {
                ticket.consumeCallback();
            }
        }
        if (waiting != null) {
            final int ordinal = status.ordinal();
            for (int i = 0; i < waiting.count; i++) {
                try {
                    waiting.holders[i].slotDependencyReached(waiting.slots[i], ordinal);
                } catch (Throwable t) {
                    t.printStackTrace();
                }
            }
        }
        if (futureToFire != null) {
            futureToFire.complete(null);
        }
        return true;
    }

    void flushUnloadedStatus(ItemStatus<K, V, Ctx> currentStatus) {
        ArrayList<CompletableFuture<Void>> futuresToFire = null;
        if (currentStatus.getNext() == null) {
            return;
        }
        synchronized (this) {
            ItemStatus<K, V, Ctx> targetStatus = this.getTargetStatus();
            if (targetStatus.getNext() == null) {
                return;
            }
            for (int i = Math.max(currentStatus.ordinal(), targetStatus.ordinal()) + 1; i < this.futures.length; i ++) {
                CompletableFuture<Void> oldFuture = this.futures[i];
                this.futures[i] = UNLOADED_FUTURE;
                // Completing a done future is a no-op, but completeExceptionally still allocates
                // its result wrapper first; UNLOADED_FUTURE itself is always done.
                if (oldFuture.isDone()) continue;
                if (futuresToFire == null) futuresToFire = new ArrayList<>();
                futuresToFire.add(oldFuture);
            }
        }
        if (futuresToFire != null) {
            for (int i = 0, finalFuturesToFireSize = futuresToFire.size(); i < finalFuturesToFireSize; i++) {
                CompletableFuture<Void> future = futuresToFire.get(i);
                future.completeExceptionally(UNLOADED_EXCEPTION);
            }
        }
    }

    void validateCompletedFutures(ItemStatus<K, V, Ctx> current) {
        synchronized (this) {
            for (int i = this.unloadedStatus.ordinal() + 1; i <= current.ordinal(); i++) {
                CompletableFuture<Void> future = this.futures[i];
                Assertions.assertTrue(future != UNLOADED_FUTURE, "Future for loaded status cannot be UNLOADED_FUTURE");
                Assertions.assertTrue(future.isDone(), "Future for loaded status must be completed");
            }
        }
    }

    void validateAllFutures() {
        synchronized (this) {
            final int status = this.getStatus().ordinal();
            final int target = this.tickets.targetOrdinal();
            for (int i = this.unloadedStatus.ordinal() + 1; i < this.futures.length; i++) {
                CompletableFuture<Void> future = this.futures[i];
                if (i <= status) {
                    Assertions.assertTrue(future.isDone(), "Future for loaded status must be completed");
                }
                if (i <= target) {
                    Assertions.assertTrue(future != UNLOADED_FUTURE, "Future for requested status cannot be UNLOADED_FUTURE");
                } else {
                    Assertions.assertTrue(future == UNLOADED_FUTURE, "Future for non-requested status must be UNLOADED_FUTURE");
                }
            }
        }
    }

    void validateRequestedFutures(ItemStatus<K, V, Ctx> current) {
        synchronized (this) {
            for (int i = this.unloadedStatus.ordinal() + 1; i <= current.ordinal(); i++) {
                CompletableFuture<Void> future = this.futures[i];
                Assertions.assertTrue(future != UNLOADED_FUTURE, "Future for requested status cannot be UNLOADED_FUTURE");
            }
        }
    }

    public synchronized void setDependencies(ItemStatus<K, V, Ctx> status, KeyStatusPair<K, V, Ctx>[] dependencies) {
        assertOpen();
        final int ordinal = status.ordinal();
        if (dependencies != null) {
            Assertions.assertTrue(this.requestedDependencies[ordinal] == null, "Duplicate setDependencies call");
            this.requestedDependencies[ordinal] = dependencies;
        } else {
            Assertions.assertTrue(this.requestedDependencies[ordinal] != null, "Duplicate setDependencies call");
            this.requestedDependencies[ordinal] = null;
        }
    }

    public synchronized KeyStatusPair<K, V, Ctx>[] getDependencies(ItemStatus<K, V, Ctx> status) {
        assertOpen();
        return this.requestedDependencies[status.ordinal()];
    }

    public K getKey() {
        return this.key;
    }

    /**
     * SuperChunk: fail every still-pending future strictly above {@code current} with
     * {@link #UNLOADED_EXCEPTION}, because this holder is {@link #FLAG_BROKEN} and will never reach
     * those statuses.
     *
     * <p>Without this, a broken item's higher-status futures are simply abandoned. Removal and
     * downgrade both complete them ({@code setStatus} above, and {@code releaseTicket}), but the
     * broken path did not — {@code StatusAdvancingScheduler.tickHandle0} just returns when it sees
     * the flag. Anything waiting on one of those futures then waits forever. In SuperChunk that is
     * the server thread: a chunk whose upgrade threw gets MARK_BROKEN, but its vanilla ticket level
     * still satisfies {@code ServerChunkCache.chunkAbsent}, so {@code getChunk} walks into
     * {@code managedBlock(future::isDone)} on a future nothing will ever complete and the watchdog
     * kills the server 60s later with no indication of the cause (GitHub issue #7; reproduced
     * locally by corrupting a chunk in a region file).
     *
     * <p>{@link #UNLOADED_EXCEPTION} specifically, not the original worldgen throwable:
     * {@code NewChunkHolderVanillaInterface.wrapOptionalChunkFuture} maps that one exception to
     * {@code ChunkResult} "Unloaded chunk" and sneaky-rethrows anything else. Mapping it to
     * "unloaded" is what vanilla does with a chunk that failed to load — a non-creating
     * {@code getChunk} gets null, a creating one throws "Chunk not there when requested" — so the
     * failure is immediate and the earlier "Error upgrading chunk" line in the log is the diagnosis.
     *
     * <p>Items waiting on it through a dependency ticket (for a chunk, the neighbours that need it at
     * a status it will never reach) are not broken; {@link StatusAdvancingScheduler#failWaitersBehind}
     * fails their futures through this same method.
     *
     * <p>Futures are collected under the monitor but completed outside it: completion runs dependent
     * stages inline, and those reach back into this holder.
     *
     * <p>Not a permanent state. {@code FLAG_BROKEN} is cleared when the item finally unloads
     * ({@code ReadFromDisk(Async).downgradeFromThis}), and the downgrade path in {@code setStatus}
     * above replaces every {@code isDone()} future with a fresh one, so a later reload starts clean.
     */
    int failPendingFuturesAbove(ItemStatus<K, V, Ctx> current) {
        ArrayList<CompletableFuture<Void>> toFail = null;
        synchronized (this) {
            for (int i = current.ordinal() + 1; i < this.futures.length; i++) {
                final CompletableFuture<Void> future = this.futures[i];
                if (future != UNLOADED_FUTURE && !future.isDone()) {
                    if (toFail == null) toFail = new ArrayList<>();
                    toFail.add(future);
                }
            }
        }
        if (toFail == null) {
            return 0;
        }
        for (int i = 0, size = toFail.size(); i < size; i++) {
            toFail.get(i).completeExceptionally(UNLOADED_EXCEPTION);
        }
        return toFail.size();
    }

    public CompletableFuture<Void> getFutureForStatus(ItemStatus<K, V, Ctx> status) {
        synchronized (this) {
            return this.futures[status.ordinal()].thenApply(Function.identity());
        }
    }

    /**
     * Only for trusted methods
     */
    public CompletableFuture<Void> getFutureForStatus0(ItemStatus<K, V, Ctx> status) {
        synchronized (this) {
            return this.futures[status.ordinal()];
        }
    }
    
    public AtomicReference<V> getItem() {
        return this.item;
    }

    /**
     * Get the user data of this item.
     *
     * @apiNote it is the caller's obligation to ensure the holder is not closed
     * @return the user data
     */
    public AtomicReference<UserData> getUserData() {
        return this.userData;
    }

    public int getFlags() {
        return this.flags;
    }

    /**
     * SuperChunk: how many open holders, across every scheduler, are {@link #FLAG_BROKEN} right now.
     * Zero in a healthy game, which lets a waiter skip
     * {@link StatusAdvancingScheduler#findBrokenBlocker} with one volatile read. Counted on the flag's
     * transitions only; a holder released while still broken is uncounted in {@link #release()}.
     */
    public static int brokenItemCount() {
        return BROKEN_ITEMS.get();
    }

    private static final AtomicInteger BROKEN_ITEMS = new AtomicInteger();

    public void setFlag(int flag) {
        assertOpen();
        final int prev = FLAGS_UPDATER.getAndUpdate(this, operand -> operand | flag);
        if ((flag & FLAG_BROKEN) != 0 && (prev & FLAG_BROKEN) == 0) {
            BROKEN_ITEMS.incrementAndGet();
        }
    }

    /**
     * Note: do not use this unless you know what you are doing
     */
    public void clearFlag(int flag) {
        assertOpen();
        Assertions.assertTrue((flag & FLAG_REMOVED) == 0, "Cannot clear FLAG_REMOVED");
        final int prev = FLAGS_UPDATER.getAndUpdate(this, operand -> operand & ~flag);
        if ((flag & FLAG_BROKEN) != 0 && (prev & FLAG_BROKEN) != 0) {
            BROKEN_ITEMS.decrementAndGet();
        }
    }

    void release() {
        assertOpen();
        synchronized (this) {
            this.tickets.assertEmpty();
        }
        final int prev = FLAGS_UPDATER.getAndUpdate(this, operand -> operand | FLAG_REMOVED);
        if ((prev & FLAG_BROKEN) != 0 && (prev & FLAG_REMOVED) == 0) {
            BROKEN_ITEMS.decrementAndGet();
        }
    }

    public void addDependencyTicket(StatusAdvancingScheduler<K, V, Ctx, ?> scheduler, K key, ItemStatus<K, V, Ctx> status, Runnable callback) {
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.DEP_ADD);
        synchronized (this.dependencyInfos) {
            final DependencyInfo info = this.dependencyInfos.computeIfAbsent(key, k -> new DependencyInfo(status.getAllStatuses().length));
            final int ordinal = status.ordinal();
            if (info.refCnt[ordinal] == -1) {
                info.refCnt[ordinal] = 0;
                info.callbacks[ordinal] = new ObjectArrayList<>();
                scheduler.addTicket(key, ItemTicket.TicketType.DEPENDENCY, this.getKey(), status, () -> {
                    final ObjectArrayList<Runnable> list;
                    synchronized (this.dependencyInfos) {
                        list = info.callbacks[ordinal];
                        if (list != null) {
                            info.callbacks[ordinal] = null;
                        }
                    }
                    if (list != null) {
                        for (Runnable runnable : list) {
                            try {
                                runnable.run();
                            } catch (Throwable t) {
                                t.printStackTrace();
                            }
                        }
                    }
                });
            }
            info.refCnt[ordinal] ++;
            final ObjectArrayList<Runnable> list = info.callbacks[ordinal];
            if (list != null) {
                list.add(callback);
            } else {
                callback.run();
            }
        }
    }

    public void removeDependencyTicket(StatusAdvancingScheduler<K, V, Ctx, ?> scheduler, K key, ItemStatus<K, V, Ctx> status) {
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.DEP_REMOVE);
        synchronized (this.dependencyInfos) {
            final DependencyInfo info = this.dependencyInfos.get(key);
            Assertions.assertTrue(info != null);
            final int old = info.refCnt[status.ordinal()]--;
            Assertions.assertTrue(old > 0);
            if (old == 1) {
                dependencyDirty = true;
            }
        }
    }

    /**
     * SuperChunk: takes this item's tickets on a whole dependency array, and lets {@code wait}
     * (may be null) know once every one of them has reached its status.
     *
     * <p>An array whose pairs carry no slot goes through {@link #addDependencyTicket} pair by
     * pair, as it always did. An array with slots ({@link KeyStatusPair#slot()}) is the usual case
     * for a chunk, whose dependencies are the chunks within 8 of it, and is kept in flat arrays
     * indexed by slot instead of one object per dependency in a hash table:
     * <ul>
     *   <li>{@link #slotRefs} has one byte per status and slot: whether this item holds a ticket
     *       there and how many of its statuses need it. A generating chunk asks for the same 288
     *       neighbours at six statuses in a row; after the first that is 288 byte increments under
     *       one lock, where it was 288 lock round trips over 288 separately allocated records.</li>
     *   <li>{@link #slotHolders} keeps the item of each slot, so giving a ticket back needs no
     *       lookup by key, and the owner's context is built from it.</li>
     *   <li>The ticket itself is a bit on the dependency's side ({@link #addSlotTicket}): no
     *       ticket object, no callback object, no concurrent set.</li>
     * </ul>
     * A dependency that is below its status when the ticket is added is marked
     * {@link #REF_PENDING}, and {@link #REF_WAITED} when {@code wait} counts on it. It reports
     * through {@link #slotDependencyReached}, which counts the wait down.
     */
    void addDependencyTickets(StatusAdvancingScheduler<K, V, Ctx, ?> scheduler, KeyStatusPair<K, V, Ctx>[] dependencies, DependencyWait wait) {
        final int size = dependencies.length;
        if (size == 0) {
            if (wait != null && this.endDependencyWait(wait)) {
                wait.onAllSatisfied.run();
            }
            return;
        }
        if (dependencies[0].slot() < 0) {
            final Runnable callback;
            if (wait != null) {
                synchronized (this.dependencyInfos) {
                    wait.remaining = size;
                    if (!wait.ended) {
                        this.dependencyWait = wait;
                    }
                }
                callback = () -> this.dependencySatisfied(wait);
            } else {
                callback = StatusAdvancingScheduler.NO_OP;
            }
            for (KeyStatusPair<K, V, Ctx> dependency : dependencies) {
                Assertions.assertTrue(!dependency.key().equals(this.key));
                this.addDependencyTicket(scheduler, dependency.key(), dependency.status(), callback);
            }
            this.completeQuietFuture();
            return;
        }
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.add(dev.superchunk.diag.SchedStats.DEP_ADD, size);
        Runnable complete = null;
        synchronized (this.dependencyInfos) {
            int min = Integer.MAX_VALUE;
            int max = -1;
            for (KeyStatusPair<K, V, Ctx> dependency : dependencies) {
                final int slot = dependency.slot();
                if (slot < min) min = slot;
                if (slot > max) max = slot;
            }
            Assertions.assertTrue(min >= 0 && max < scheduler.dependencySlotCount(), "dependency slot out of range");
            this.ensureSlotRange(min, max);
            final byte[][] allRefs = this.slotRefs;
            final int base = this.slotBase;
            final int length = this.slotHolders.length;
            int pending = 0;
            for (KeyStatusPair<K, V, Ctx> dependency : dependencies) {
                final int index = dependency.slot() - base;
                final ItemStatus<K, V, Ctx> status = dependency.status();
                final int ordinal = status.ordinal();
                byte[] refs = allRefs[ordinal];
                if (refs == null) {
                    refs = allRefs[ordinal] = new byte[length];
                }
                int state = refs[index] & 0xff;
                final int count = state & REF_COUNT;
                if (count == 0) {
                    // adds the ticket and names its item in slotHolders, or throws having done neither
                    state = scheduler.addSlotTicket(this, dependency.slot(), status) ? 2 : 2 | REF_PENDING;
                    this.slotTickets++;
                } else {
                    Assertions.assertTrue(count < REF_COUNT, "too many references to one dependency");
                    if (count == 1) {
                        this.slotUnreferenced--;
                    }
                    state++;
                }
                if (wait != null && (state & REF_PENDING) != 0) {
                    state |= REF_WAITED;
                    pending++;
                }
                refs[index] = (byte) state;
            }
            if (wait != null && !wait.ended) {
                if (pending == 0) {
                    wait.ended = true;
                    complete = wait.onAllSatisfied;
                } else {
                    wait.remaining = pending;
                    this.dependencyWait = wait;
                }
            }
        }
        if (complete != null) {
            complete.run();
        } else if (wait != null) {
            this.completeQuietFuture();
        }
    }

    /** SuperChunk: one dependency of a wait on an array without slots has reached its status. */
    private void dependencySatisfied(DependencyWait wait) {
        final Runnable complete;
        synchronized (this.dependencyInfos) {
            if (wait.ended || --wait.remaining != 0) {
                return;
            }
            wait.ended = true;
            if (this.dependencyWait == wait) {
                this.dependencyWait = null;
            }
            complete = wait.onAllSatisfied;
        }
        complete.run();
    }

    /**
     * SuperChunk: ends {@code wait} without its dependencies having been reached (a cancelled
     * upgrade).
     *
     * @return false when it had ended already, by this or by its last dependency arriving
     */
    boolean endDependencyWait(DependencyWait wait) {
        synchronized (this.dependencyInfos) {
            if (wait.ended) {
                return false;
            }
            wait.ended = true;
            if (this.dependencyWait == wait) {
                this.dependencyWait = null;
            }
            return true;
        }
    }

    /**
     * SuperChunk: the dependency at {@code slot} says it has reached the status {@code ordinal}
     * (from its {@link #setStatus}, outside its monitor).
     *
     * <p>The word is checked against the dependency itself: only a ticket still marked pending
     * on an item that is at the status now counts. A report can be late (its ticket given back
     * since, and maybe a new one taken on an item that has gone down again in between); such a
     * report finds either no pending ticket or an item below the status and is dropped, and the
     * new ticket gets its own. A ticket held on an item at or above the status keeps it there,
     * so accepting on what the item says now is never early.
     */
    void slotDependencyReached(int slot, int ordinal) {
        Runnable complete = null;
        synchronized (this.dependencyInfos) {
            final byte[][] allRefs = this.slotRefs;
            final byte[] refs = allRefs != null ? allRefs[ordinal] : null;
            final int index = slot - this.slotBase;
            if (refs == null || index < 0 || index >= refs.length) {
                return;
            }
            final int state = refs[index] & 0xff;
            if ((state & REF_PENDING) == 0) {
                return;
            }
            final ItemHolder<K, V, Ctx, ?> dependency = this.slotHolders[index];
            if (dependency == null || dependency.getStatus().ordinal() < ordinal) {
                return;
            }
            refs[index] = (byte) (state & REF_COUNT);
            if ((state & REF_WAITED) != 0) {
                final DependencyWait wait = this.dependencyWait;
                if (wait != null && --wait.remaining == 0) {
                    wait.ended = true;
                    this.dependencyWait = null;
                    complete = wait.onAllSatisfied;
                }
            }
        }
        if (complete != null) {
            complete.run();
        }
    }

    /**
     * SuperChunk: gives back what {@link #addDependencyTickets} took for the same array. The
     * tickets themselves stay until the next {@link #cleanupDependencies}, as before: a chunk on
     * its way through the statuses asks for most of them again at once.
     */
    void removeDependencyTickets(StatusAdvancingScheduler<K, V, Ctx, ?> scheduler, KeyStatusPair<K, V, Ctx>[] dependencies) {
        if (dependencies.length == 0) {
            return;
        }
        if (dependencies[0].slot() < 0) {
            for (KeyStatusPair<K, V, Ctx> dependency : dependencies) {
                this.removeDependencyTicket(scheduler, dependency.key(), dependency.status());
            }
            return;
        }
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.add(dev.superchunk.diag.SchedStats.DEP_REMOVE, dependencies.length);
        synchronized (this.dependencyInfos) {
            final byte[][] allRefs = this.slotRefs;
            Assertions.assertTrue(allRefs != null);
            final int base = this.slotBase;
            for (KeyStatusPair<K, V, Ctx> dependency : dependencies) {
                final byte[] refs = allRefs[dependency.status().ordinal()];
                final int index = dependency.slot() - base;
                Assertions.assertTrue(refs != null && index >= 0 && index < refs.length);
                final int state = refs[index] & 0xff;
                final int count = state & REF_COUNT;
                Assertions.assertTrue(count > 1);
                // no wait counts on it any more: a release is the end of the upgrade that waited
                refs[index] = (byte) ((state - 1) & ~REF_WAITED);
                if (count == 2) {
                    this.slotUnreferenced++;
                    this.dependencyDirty = true;
                }
            }
        }
    }

    /** Makes the slot arrays cover {@code min..max}. Call under the lock. */
    @SuppressWarnings("unchecked")
    private void ensureSlotRange(int min, int max) {
        if (this.slotHolders == null) {
            this.slotRefs = new byte[this.unloadedStatus.getAllStatuses().length][];
            this.slotHolders = new ItemHolder[max - min + 1];
            this.slotBase = min;
            return;
        }
        final int base = this.slotBase;
        final int end = base + this.slotHolders.length - 1;
        if (min < base || max > end) {
            final int newBase = Math.min(min, base);
            this.resizeSlots(newBase, Math.max(max, end) - newBase + 1);
        }
    }

    /** Moves the slot arrays to cover {@code newLength} slots from {@code newBase}; what falls outside must be empty. */
    @SuppressWarnings("unchecked")
    private void resizeSlots(int newBase, int newLength) {
        final int oldLength = this.slotHolders.length;
        final int shift = this.slotBase - newBase;
        final int from = Math.max(0, -shift);
        final int count = Math.min(oldLength, newLength - shift) - from;
        final ItemHolder<K, V, Ctx, ?>[] holders = new ItemHolder[newLength];
        if (count > 0) {
            System.arraycopy(this.slotHolders, from, holders, from + shift, count);
        }
        this.slotHolders = holders;
        for (int ordinal = 0; ordinal < this.slotRefs.length; ordinal++) {
            final byte[] old = this.slotRefs[ordinal];
            if (old != null) {
                final byte[] refs = new byte[newLength];
                if (count > 0) {
                    System.arraycopy(old, from, refs, from + shift, count);
                }
                this.slotRefs[ordinal] = refs;
            }
        }
        this.slotBase = newBase;
    }

    /** SuperChunk: the item this one's tickets of {@code slot} are on, or null. Call under the dependency lock. */
    ItemHolder<K, V, Ctx, ?> slotHolder(int slot) {
        return this.slotHolders[slot - this.slotBase];
    }

    /** SuperChunk: see {@link #slotHolder}. Call under the dependency lock. */
    void setSlotHolder(int slot, ItemHolder<K, V, Ctx, ?> holder) {
        this.slotHolders[slot - this.slotBase] = holder;
    }

    /**
     * SuperChunk: the items this one holds a dependency ticket on, by slot (a copy of
     * {@code slotCount} entries; those without a ticket are null), or null when it holds none by
     * slot. A ticket keeps its item from being removed, so each is the item currently registered
     * for that key.
     */
    public ItemHolder<K, V, Ctx, ?>[] dependencyHoldersBySlot(int slotCount) {
        synchronized (this.dependencyInfos) {
            final ItemHolder<K, V, Ctx, ?>[] holders = this.slotHolders;
            if (holders == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            final ItemHolder<K, V, Ctx, ?>[] out = new ItemHolder[slotCount];
            System.arraycopy(holders, 0, out, this.slotBase, holders.length);
            return out;
        }
    }

    /** SuperChunk: one entry of {@link #dependencyHoldersBySlot}: the item this one holds a ticket on at {@code slot}, or null. */
    public ItemHolder<K, V, Ctx, ?> dependencyHolder(int slot) {
        synchronized (this.dependencyInfos) {
            final ItemHolder<K, V, Ctx, ?>[] holders = this.slotHolders;
            final int index = slot - this.slotBase;
            return holders != null && index >= 0 && index < holders.length ? holders[index] : null;
        }
    }

    /**
     * SuperChunk: something the scheduler's owner worked out from {@link #dependencyHoldersBySlot}
     * and wants to use again (the chunk system: the neighbour table of a generation step, the
     * same 289 chunks for six steps in a row). It is dropped when this item gives a slot ticket
     * back, because only a held ticket keeps the item of a slot the same. {@link #dependencyEpoch}
     * read before the holders were, and passed to {@link #setDependencyView}, makes sure a view
     * built from holders that have changed since is not kept.
     */
    public Object getDependencyView() {
        synchronized (this.dependencyInfos) {
            return this.dependencyView;
        }
    }

    public int dependencyEpoch() {
        synchronized (this.dependencyInfos) {
            return this.slotEpoch;
        }
    }

    public void setDependencyView(Object view, int epoch) {
        synchronized (this.dependencyInfos) {
            if (this.slotEpoch == epoch && this.slotHolders != null) {
                this.dependencyView = view;
            }
        }
    }

    /** For tests: how many slots the slot arrays cover now (0 without them) and how many slot tickets are held. */
    int slotArrayLength() {
        synchronized (this.dependencyInfos) {
            return this.slotHolders != null ? this.slotHolders.length : 0;
        }
    }

    int slotTicketCount() {
        synchronized (this.dependencyInfos) {
            return this.slotTickets;
        }
    }

    public boolean isDependencyDirty() {
        synchronized (this.dependencyInfos) {
            return this.dependencyDirty;
        }
    }

    public boolean holdsDependency() {
        synchronized (this.dependencyInfos) {
            if (this.slotTickets > 0) {
                return true;
            }
            for (ObjectBidirectionalIterator<Object2ReferenceMap.Entry<K, DependencyInfo>> iterator = this.dependencyInfos.object2ReferenceEntrySet().fastIterator(); iterator.hasNext(); ) {
                final Object2ReferenceMap.Entry<K, DependencyInfo> entry = iterator.next();
                final DependencyInfo info = entry.getValue();
                int[] refCnt = info.refCnt;
                for (int i : refCnt) {
                    if (i != -1) return true;
                }
            }
            return false;
        }
    }

    public void cleanupDependencies(StatusAdvancingScheduler<K, V, Ctx, ?> scheduler) {
        synchronized (this.dependencyInfos) {
            if (!dependencyDirty) return;
            for (ObjectBidirectionalIterator<Object2ReferenceMap.Entry<K, DependencyInfo>> iterator = this.dependencyInfos.object2ReferenceEntrySet().fastIterator(); iterator.hasNext(); ) {
                Object2ReferenceMap.Entry<K, DependencyInfo> entry = iterator.next();
                final K key = entry.getKey();
                final DependencyInfo info = entry.getValue();
                int[] refCnt = info.refCnt;
                boolean isEmpty = true;
                for (int ordinal = 0, refCntLength = refCnt.length; ordinal < refCntLength; ordinal++) {
                    if (refCnt[ordinal] == 0) {
                        scheduler.removeTicket(key, ItemTicket.TicketType.DEPENDENCY, this.getKey(), this.unloadedStatus.getAllStatuses()[ordinal]);
                        refCnt[ordinal] = -1;
                        info.callbacks[ordinal] = null;
                    }
                    if (refCnt[ordinal] != -1) isEmpty = false;
                }
                if (isEmpty) {
                    iterator.remove();
                }
            }
            if (this.slotUnreferenced > 0) {
                this.cleanupSlotTickets(scheduler);
            }
            dependencyDirty = false;
        }
    }

    /** Arrays longer than this are cut down to the slots still in use after a cleanup. */
    private static final int SLOT_TRIM_ABOVE = 64;

    /**
     * SuperChunk: gives back every slot ticket no status needs. Call under the lock.
     *
     * <p>What stays is usually the few near dependencies of a finished chunk, so the arrays are
     * cut down to the slots between the first and the last still in use: a loaded chunk keeps
     * some 40 slots instead of 289.
     */
    private void cleanupSlotTickets(StatusAdvancingScheduler<K, V, Ctx, ?> scheduler) {
        final byte[][] allRefs = this.slotRefs;
        final ItemHolder<K, V, Ctx, ?>[] holders = this.slotHolders;
        final ItemStatus<K, V, Ctx>[] statuses = this.unloadedStatus.getAllStatuses();
        final int base = this.slotBase;
        this.slotEpoch++;
        this.dependencyView = null;
        for (int ordinal = 0; ordinal < allRefs.length && this.slotUnreferenced > 0; ordinal++) {
            final byte[] refs = allRefs[ordinal];
            if (refs == null) {
                continue;
            }
            for (int index = 0; index < refs.length; index++) {
                if ((refs[index] & REF_COUNT) != 1) {
                    continue;
                }
                refs[index] = 0;
                this.slotUnreferenced--;
                this.slotTickets--;
                final ItemHolder<K, V, Ctx, ?> dependency = holders[index];
                boolean held = false;
                for (int other = 0; other < allRefs.length && !held; other++) {
                    held = allRefs[other] != null && allRefs[other][index] != 0;
                }
                if (!held) {
                    holders[index] = null;
                }
                scheduler.removeSlotTicket(this, dependency, base + index, statuses[ordinal]);
            }
        }
        if (this.slotTickets == 0) {
            this.slotRefs = null;
            this.slotHolders = null;
            this.slotBase = 0;
            return;
        }
        if (holders.length > SLOT_TRIM_ABOVE) {
            int first = Integer.MAX_VALUE;
            int last = -1;
            for (int ordinal = 0; ordinal < allRefs.length; ordinal++) {
                final byte[] refs = allRefs[ordinal];
                if (refs == null) {
                    continue;
                }
                boolean used = false;
                for (int index = 0; index < refs.length; index++) {
                    if (refs[index] != 0) {
                        used = true;
                        if (index < first) first = index;
                        if (index > last) last = index;
                    }
                }
                if (!used) {
                    allRefs[ordinal] = null;
                }
            }
            if ((last - first + 1) * 2 <= holders.length) {
                this.resizeSlots(base + first, last - first + 1);
            }
        }
    }

    private void assertOpen() {
        Assertions.assertTrue(isOpen());
    }

    public boolean isOpen() {
        return (this.getFlags() & FLAG_REMOVED) == 0;
    }

    private static class DependencyInfo {
        private final int[] refCnt;
        private final ObjectArrayList<Runnable>[] callbacks;

        private DependencyInfo(int statuses) {
            this.refCnt = new int[statuses];
            this.callbacks = new ObjectArrayList[statuses];
            Arrays.fill(this.refCnt, -1);
        }
    }
}
