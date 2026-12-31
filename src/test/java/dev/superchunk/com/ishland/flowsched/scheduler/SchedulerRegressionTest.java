package dev.superchunk.com.ishland.flowsched.scheduler;

import dev.superchunk.com.ishland.flowsched.executor.ExecutorManager;
import dev.superchunk.com.ishland.flowsched.executor.LockToken;
import dev.superchunk.com.ishland.flowsched.executor.Task;
import dev.superchunk.com.ishland.flowsched.structs.DynamicPriorityQueue;
import dev.superchunk.com.ishland.flowsched.structs.OneTaskAtATimeExecutor;
import io.reactivex.rxjava3.core.Completable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/** Standalone regression checks; no Minecraft bootstrap or external test framework is needed. */
public final class SchedulerRegressionTest {
    public static void main(String[] args) throws Exception {
        checkTicketTargets();
        checkBrokenHolderFutures();
        checkBrokenSchedulerFutures();
        checkBrokenDependencyBlocker();
        checkQuietWhileWaiting(false);
        checkQuietWhileWaiting(true);
        checkSerialExecutor();
        checkWorkerLocks();
        checkDeferredReleasesAndFailures();
        checkStarvationFloor();
        checkQueueEntries();
        checkQueueHandOver();
        checkPoolWakeups();
        checkPoolHandOver();
        checkSettledTicketTicks();
        checkTicketChurn();
        checkDependencySlots();
        checkSlotTables();
        checkBrokenSlotDependency();
        checkSlotGrid();
        System.out.println("Scheduler regression checks passed");
    }

    private static void checkTicketTargets() {
        Random random = new Random(0x51cedL);
        // Include nonzero initial statuses and temporarily negative counts: a concurrent remove
        // can acquire the holder monitor before its matching add updates the unchecked count.
        for (Status initial : Status.ALL) {
            TicketSet<Integer, Object, Object> tickets = new TicketSet<>(initial, new ObjectFactory.DefaultObjectFactory());
            int[] counts = new int[Status.ALL.length];
            require(tickets.getTargetStatus() == initial, "initial target");
            for (int step = 0; step < 100_000; step++) {
                int index = random.nextInt(counts.length);
                ItemTicket<Integer, Object, Object> ticket = ticket(index, index);
                if (random.nextBoolean()) {
                    tickets.addUnchecked(ticket);
                    counts[index]++;
                } else {
                    tickets.removeUnchecked(ticket);
                    counts[index]--;
                }
                int expected = 0;
                for (int i = 1; i < counts.length; i++) {
                    if (counts[i] > 0) expected = i;
                }
                require(tickets.getTargetStatus().ordinal() == expected, "target after unchecked mutation");
            }
        }

        TicketSet<Integer, Object, Object> tickets = new TicketSet<>(Status.ALL[0], new ObjectFactory.DefaultObjectFactory());
        List<ItemTicket<Integer, Object, Object>> pending = new ArrayList<>();
        for (int status = 0; status < Status.ALL.length; status++) {
            for (int source = 0; source < 20; source++) {
                ItemTicket<Integer, Object, Object> ticket = ticket(status, source);
                require(tickets.checkAdd(ticket), "new ticket rejected");
                require(!tickets.checkAdd(ticket(status, source)), "duplicate ticket accepted");
                tickets.addUnchecked(ticket);
                pending.add(ticket);
            }
        }
        while (!pending.isEmpty()) {
            ItemTicket<Integer, Object, Object> ticket = pending.remove(random.nextInt(pending.size()));
            require(tickets.checkRemove(ticket), "ticket removal failed");
            require(!tickets.checkRemove(ticket), "duplicate removal accepted");
            tickets.removeUnchecked(ticket);
            int expected = pending.stream().mapToInt(t -> t.getTargetStatus().ordinal()).max().orElse(0);
            require(tickets.getTargetStatus().ordinal() == expected, "target after removing checked ticket");
        }
        tickets.assertEmpty();
    }

    private static ItemTicket<Integer, Object, Object> ticket(int status, int source) {
        return new ItemTicket<>(ItemTicket.TicketType.DEPENDENCY, source, Status.ALL[status], null);
    }

    private static void checkBrokenHolderFutures() {
        ItemHolder<Integer, Object, Object, Object> holder = new ItemHolder<>(
                Status.ALL[0], 42, new ObjectFactory.DefaultObjectFactory(), Runnable::run);
        ItemTicket<Integer, Object, Object> ticket = ticket(7, 42);
        holder.addTicket(ticket);
        List<CompletableFuture<Void>> original = new ArrayList<>();
        for (int status = 1; status <= 7; status++) {
            original.add(holder.getFutureForStatus0(Status.ALL[status]));
        }
        holder.setStatus(Status.ALL[1], false);
        holder.setStatus(Status.ALL[2], false);

        List<CompletableFuture<Void>> callbacks = new ArrayList<>();
        for (int status = 3; status <= 7; status++) {
            CompletableFuture<Void> future = holder.getFutureForStatus(Status.ALL[status]);
            require(!future.isDone(), "higher status completed before the holder failed");
            callbacks.add(future.handle((unused, failure) -> {
                require(!Thread.holdsLock(holder), "failure callback ran under the holder monitor");
                // Real dependents can query their holder while reacting to the failure.
                require(holder.getTargetStatus() == Status.ALL[7], "failure changed the ticket target");
                return null;
            }));
        }

        holder.setFlag(ItemHolder.FLAG_BROKEN);
        holder.failPendingFuturesAbove(holder.getStatus());
        for (CompletableFuture<Void> callback : callbacks) requireSucceeded(callback);
        for (int status = 1; status <= 7; status++) {
            if (status <= 2) {
                requireSucceeded(original.get(status - 1));
                requireSucceeded(holder.getFutureForStatus(Status.ALL[status]));
            } else {
                requireUnloaded(original.get(status - 1));
                requireUnloaded(holder.getFutureForStatus(Status.ALL[status]));
            }
        }
        // Repeated dirty ticks must leave the same failure visible to later callers.
        holder.failPendingFuturesAbove(holder.getStatus());
        requireUnloaded(holder.getFutureForStatus(Status.ALL[7]));
        holder.validateAllFutures();

        holder.removeTicket(ticket);
        holder.setStatus(Status.ALL[1], false);
        holder.setStatus(Status.ALL[0], false);
        holder.clearFlag(ItemHolder.FLAG_BROKEN);
        holder.addTicket(ticket);
        List<CompletableFuture<Void>> reloaded = new ArrayList<>();
        for (int status = 1; status <= 7; status++) {
            CompletableFuture<Void> future = holder.getFutureForStatus0(Status.ALL[status]);
            require(future != original.get(status - 1), "reload retained an earlier status future");
            require(!future.isDone(), "reload inherited an earlier completion or failure");
            reloaded.add(future);
        }
        for (int status = 1; status <= 7; status++) holder.setStatus(Status.ALL[status], false);
        for (CompletableFuture<Void> future : reloaded) requireSucceeded(future);
        for (int status = 3; status <= 7; status++) requireUnloaded(original.get(status - 1));
        holder.validateAllFutures();
    }

    private static void checkBrokenSchedulerFutures() {
        // Drive the actual scheduler through a failing upgrade, without thread timing deciding
        // whether observers subscribe before or after MARK_BROKEN.
        ArrayDeque<Runnable> work = new ArrayDeque<>();
        RuntimeException upgradeFailure = new RuntimeException("intentional status-3 upgrade failure");
        AtomicInteger failuresHandled = new AtomicInteger();
        StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = new StatusAdvancingScheduler<>() {
            @Override protected Executor getBackgroundExecutor() { return work::addLast; }
            @Override protected Status getUnloadedStatus() { return Status.ALL[0]; }
            @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus,
                    KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                if (nextStatus == Status.ALL[3]) throw upgradeFailure;
                return new Object();
            }
            @Override protected ExceptionHandlingAction handleTransactionException(
                    ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                require(isUpgrade && nextStatus == Status.ALL[3] && throwable == upgradeFailure,
                        "unexpected scheduler failure");
                failuresHandled.incrementAndGet();
                return ExceptionHandlingAction.MARK_BROKEN;
            }
        };
        AtomicInteger reachedTarget = new AtomicInteger();
        ItemHolder<Integer, Object, Object, Object> holder = scheduler.addTicket(42, Status.ALL[7], reachedTarget::incrementAndGet);
        List<CompletableFuture<Void>> observers = new ArrayList<>();
        for (int status = 1; status <= 7; status++) observers.add(holder.getFutureForStatus(Status.ALL[status]));
        int tasks = 0;
        while (!work.isEmpty()) {
            require(++tasks < 1_000, "broken holder never stopped scheduling work");
            work.removeFirst().run();
        }
        require(failuresHandled.get() == 1, "upgrade failure was not handled exactly once");
        require(holder.getStatus() == Status.ALL[2], "failed upgrade advanced the holder");
        require((holder.getFlags() & ItemHolder.FLAG_BROKEN) != 0, "failed upgrade did not mark the holder broken");
        require(reachedTarget.get() == 0, "broken holder ran a successful target callback");
        for (int status = 1; status <= 7; status++) {
            if (status <= 2) requireSucceeded(observers.get(status - 1));
            else requireUnloaded(observers.get(status - 1));
        }
        requireUnloaded(holder.getFutureForStatus(Status.ALL[7]));
    }

    private static void checkBrokenDependencyBlocker() {
        // Item 1 needs item 2 at status 4 to reach 5; item 2's upgrade to 4 fails. Item 2 is broken
        // and its futures fail. Item 1 is not broken but parks in its upgrade to 5: findBrokenBlocker
        // must name item 2, and failWaitersBehind must fail item 1's futures too (pending, they froze
        // the server thread and starved Chunky). Item 3 needs item 1 at 6 and starts after the break;
        // the periodic walk must fail it. Item 4 is healthy and must be left alone.
        ArrayDeque<Runnable> work = new ArrayDeque<>();
        RuntimeException upgradeFailure = new RuntimeException("intentional item-2 upgrade failure");
        StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = new StatusAdvancingScheduler<>() {
            @Override protected Executor getBackgroundExecutor() { return work::addLast; }
            @Override protected DepStatus getUnloadedStatus() { return DepStatus.ALL[0]; }
            @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus,
                    KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                if (holder.getKey() == 2 && nextStatus == DepStatus.ALL[4]) throw upgradeFailure;
                return new Object();
            }
            @Override protected ExceptionHandlingAction handleTransactionException(
                    ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                return ExceptionHandlingAction.MARK_BROKEN;
            }
        };
        int brokenBefore = ItemHolder.brokenItemCount();
        ItemHolder<Integer, Object, Object, Object> dependent = scheduler.addTicket(1, DepStatus.ALL[7], () -> { });
        require(scheduler.findBrokenBlocker(1, DepStatus.ALL[7], 64) == null, "healthy in-flight item reported blocked");
        int tasks = 0;
        while (!work.isEmpty()) {
            require(++tasks < 1_000, "scheduler never went idle");
            work.removeFirst().run();
        }
        ItemHolder<Integer, Object, Object, Object> broken = scheduler.getHolder(2);
        require(broken != null && (broken.getFlags() & ItemHolder.FLAG_BROKEN) != 0, "dependency was not marked broken");
        require(broken.getStatus() == DepStatus.ALL[3], "broken dependency is not at status 3");
        require(ItemHolder.brokenItemCount() == brokenBefore + 1, "broken item count did not rise by one");
        require(dependent.getStatus() == DepStatus.ALL[4], "dependent is not parked below its broken dependency");
        requireUnloaded(dependent.getFutureForStatus(DepStatus.ALL[7]));
        requireUnloaded(dependent.getFutureForStatus(DepStatus.ALL[5]));
        requireSucceeded(dependent.getFutureForStatus(DepStatus.ALL[4]));
        scheduler.addTicket(1, "late waiter", DepStatus.ALL[7], () -> { });
        requireUnloaded(dependent.getFutureForStatus(DepStatus.ALL[7]));
        ItemHolder<Integer, Object, Object, Object> chained = scheduler.addTicket(3, DepStatus.ALL[7], () -> { });
        ItemHolder<Integer, Object, Object, Object> healthy = scheduler.addTicket(4, DepStatus.ALL[7], () -> { });
        while (!work.isEmpty()) {
            require(++tasks < 2_000, "scheduler never went idle");
            work.removeFirst().run();
        }
        require(chained.getStatus() == DepStatus.ALL[4], "chained item is not parked below the stuck one");
        require(!chained.getFutureForStatus(DepStatus.ALL[7]).isDone(), "test premise: the chained item's future is pending");
        require(scheduler.failWaitersBehindBroken() == 1, "the periodic walk did not fail exactly the chained item");
        requireUnloaded(chained.getFutureForStatus(DepStatus.ALL[7]));
        requireSucceeded(healthy.getFutureForStatus(DepStatus.ALL[7]));
        require(scheduler.failWaitersBehindBroken() == 0, "a second walk failed something again");
        require(scheduler.findBrokenBlocker(1, DepStatus.ALL[7], 64) == 2, "blocker not found through the dependency");
        require(scheduler.findBrokenBlocker(1, DepStatus.ALL[5], 64) == 2, "blocker not found for the next status");
        require(scheduler.findBrokenBlocker(1, DepStatus.ALL[4], 64) == null, "a reached status reported blocked");
        require(scheduler.findBrokenBlocker(2, DepStatus.ALL[7], 64) == 2, "a broken item is its own blocker");
        require(scheduler.findBrokenBlocker(5, DepStatus.ALL[7], 64) == null, "an absent item reported blocked");
        require(scheduler.findBrokenBlocker(3, DepStatus.ALL[7], 64) == 2, "blocker not found through a stuck item");
        require(scheduler.findBrokenBlocker(4, DepStatus.ALL[7], 64) == null, "a healthy item reported blocked");
        require(scheduler.findBrokenBlocker(1, DepStatus.ALL[7], 0) == null, "the node budget was not honoured");
    }

    /** Like {@link Status}, but status 5 of item 1 needs item 2 at status 4, and of item 3 item 1 at 6. */
    /** Item 1's step to 4 waits for a gate, and its step to 5 for item 2 at 4 (checkQuietWhileWaiting). */
    private record QuietStatus(int ordinal) implements ItemStatus<Integer, Object, Object> {
        private static final QuietStatus[] ALL = new QuietStatus[16];
        static {
            for (int i = 0; i < ALL.length; i++) ALL[i] = new QuietStatus(i);
        }
        private static volatile Completable stepToFour;
        private static volatile boolean slots;
        @Override public QuietStatus[] getAllStatuses() { return ALL; }
        @Override public Completable upgradeToThis(Object context, Cancellable cancellable) {
            final Completable gate = stepToFour;
            return this.ordinal == 4 && gate != null ? gate : Completable.complete();
        }
        @Override public Completable postUpgradeToThis(Object context) { return Completable.complete(); }
        @Override public Completable preDowngradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public Completable downgradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @SuppressWarnings("unchecked")
        @Override public KeyStatusPair<Integer, Object, Object>[] getDependencies(ItemHolder<Integer, Object, Object, ?> holder) {
            if (this.ordinal == 5 && holder.getKey() == 1) {
                return new KeyStatusPair[]{slots ? new KeyStatusPair<>(2, ALL[4], 4) : new KeyStatusPair<>(2, ALL[4])};
            }
            return EMPTY_DEPENDENCIES;
        }
    }

    private record DepStatus(int ordinal) implements ItemStatus<Integer, Object, Object> {
        private static final DepStatus[] ALL = new DepStatus[16];
        static {
            for (int i = 0; i < ALL.length; i++) ALL[i] = new DepStatus(i);
        }
        @Override public DepStatus[] getAllStatuses() { return ALL; }
        @Override public Completable upgradeToThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public Completable postUpgradeToThis(Object context) { return Completable.complete(); }
        @Override public Completable preDowngradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public Completable downgradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @SuppressWarnings("unchecked")
        @Override public KeyStatusPair<Integer, Object, Object>[] getDependencies(ItemHolder<Integer, Object, Object, ?> holder) {
            if (this.ordinal == 5 && holder.getKey() == 1) {
                return new KeyStatusPair[]{new KeyStatusPair<>(2, ALL[4])};
            }
            if (this.ordinal == 5 && holder.getKey() == 3) {
                return new KeyStatusPair[]{new KeyStatusPair<>(1, ALL[6])};
            }
            return EMPTY_DEPENDENCIES;
        }
    }

    private static void requireSucceeded(CompletableFuture<Void> future) {
        require(future.isDone(), "status future never completed");
        future.join();
    }

    private static void requireUnloaded(CompletableFuture<Void> future) {
        require(future.isDone(), "broken holder abandoned a pending status future");
        try {
            future.join();
            throw new AssertionError("broken holder completed a higher status successfully");
        } catch (CompletionException failure) {
            require(failure.getCause() == ItemHolder.UNLOADED_EXCEPTION,
                    "broken holder did not expose the canonical unloaded exception");
        }
    }

    /**
     * A save asks isQuiet / getQuietFuture: an item is quiet when idle, and when all it does is wait
     * for its dependencies, which next to a broken item is for good (/save-all flush hung on it).
     * It is not while a step or a submitted op runs, and a future taken then must complete when the
     * item turns quiet, whether it goes idle or into such a wait. Item 1 needs item 2 at 4 to reach 5.
     */
    private static void checkQuietWhileWaiting(boolean slots) {
        ArrayDeque<Runnable> work = new ArrayDeque<>();
        io.reactivex.rxjava3.subjects.CompletableSubject step = io.reactivex.rxjava3.subjects.CompletableSubject.create();
        QuietStatus.stepToFour = step;
        QuietStatus.slots = slots;
        StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = new StatusAdvancingScheduler<>() {
            @Override protected Executor getBackgroundExecutor() { return work::addLast; }
            @Override protected QuietStatus getUnloadedStatus() { return QuietStatus.ALL[0]; }
            @Override protected int dependencySlotCount() { return 7; }
            @Override protected int dependencySlot(Integer item, Integer dependency) {
                int slot = dependency - item + 3;
                return slot >= 0 && slot < 7 ? slot : -1;
            }
            @Override protected Integer dependencyKey(Integer item, int slot) { return item + slot - 3; }
            @Override protected int oppositeDependencySlot(int slot) { return 6 - slot; }
            @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus,
                    KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                if (holder.getKey() == 2 && nextStatus == QuietStatus.ALL[4]) throw new RuntimeException("intentional item-2 upgrade failure");
                return new Object();
            }
            @Override protected ExceptionHandlingAction handleTransactionException(
                    ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                return ExceptionHandlingAction.MARK_BROKEN;
            }
        };
        String mode = slots ? " (slots)" : " (keys)";
        ItemHolder<Integer, Object, Object, Object> item = scheduler.addTicket(1, QuietStatus.ALL[7], () -> { });
        drain(work);
        require(item.getStatus() == QuietStatus.ALL[3], "test premise: item 1 is in its step to 4" + mode);
        require(item.isBusy() && !item.isQuiet(), "an item in a step is quiet" + mode);
        CompletableFuture<Void> whileRunning = item.getQuietFuture();
        require(!whileRunning.isDone(), "the future of an item in a step is done" + mode);
        require(item.getQuietFuture() == whileRunning, "two callers got two futures" + mode);

        step.onComplete();
        drain(work);
        require(item.getStatus() == QuietStatus.ALL[4], "test premise: item 1 waits for item 2" + mode);
        require(scheduler.findBrokenBlocker(1, QuietStatus.ALL[7], 64) == 2, "test premise: item 2 is broken" + mode);
        require(item.isBusy() && !item.getOpFuture().isDone(), "test premise: the wait counts as busy" + mode);
        require(item.isQuiet(), "an item that only waits is not quiet" + mode);
        require(whileRunning.isDone(), "a future taken during the step did not complete" + mode);
        require(item.getQuietFuture().isDone(), "the future of a waiting item is not done" + mode);
        require(item.getQuietFuture() == item.getQuietFuture(), "a waiting item's future is not stable" + mode);

        CompletableFuture<Void> op = new CompletableFuture<>();
        item.submitOp(op);
        require(!item.isQuiet(), "an item with an op running is quiet" + mode);
        CompletableFuture<Void> whileOp = item.getQuietFuture();
        require(!whileOp.isDone(), "the future of an item with an op running is done" + mode);
        op.complete(null);
        require(item.isQuiet() && whileOp.isDone(), "the end of the op did not make the waiting item quiet" + mode);

        scheduler.removeTicket(1, QuietStatus.ALL[7]);
        drain(work);
        require(!item.isOpen() || !item.isBusy() && item.isQuiet(), "a cancelled wait left the item busy" + mode);
        ItemHolder<Integer, Object, Object, Object> healthy = scheduler.addTicket(5, QuietStatus.ALL[7], () -> { });
        CompletableFuture<Void> untilIdle = healthy.getQuietFuture();
        drain(work);
        require(healthy.getStatus() == QuietStatus.ALL[7] && !healthy.isBusy(), "test premise: item 5 is idle" + mode);
        require(untilIdle.isDone() && healthy.isQuiet(), "an idle item is not quiet" + mode);
        QuietStatus.stepToFour = null;
        QuietStatus.slots = false;
    }

    private static void checkSerialExecutor() throws Exception {
        ExecutorService backing = Executors.newFixedThreadPool(4);
        ExecutorService producers = Executors.newFixedThreadPool(4);
        try {
            OneTaskAtATimeExecutor serial = new OneTaskAtATimeExecutor(new ConcurrentLinkedQueue<>(), backing);
            int taskCount = 40_000;
            AtomicIntegerArray executions = new AtomicIntegerArray(taskCount);
            AtomicInteger active = new AtomicInteger();
            AtomicInteger overlaps = new AtomicInteger();
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(taskCount);
            for (int producer = 0; producer < 4; producer++) {
                int offset = producer * (taskCount / 4);
                producers.execute(() -> {
                    await(start);
                    for (int i = 0; i < taskCount / 4; i++) {
                        int id = offset + i;
                        serial.execute(() -> {
                            if (active.incrementAndGet() != 1) overlaps.incrementAndGet();
                            executions.incrementAndGet(id);
                            active.decrementAndGet();
                            done.countDown();
                        });
                        if ((i & 31) == 0) Thread.yield();
                    }
                });
            }
            start.countDown();
            require(done.await(20, TimeUnit.SECONDS), "serial executor lost a wakeup");
            require(overlaps.get() == 0, "serial executor ran concurrent tasks");
            for (int i = 0; i < taskCount; i++) require(executions.get(i) == 1, "task did not execute exactly once");
            // Repeatedly transition from idle to running, alongside the saturated-queue case.
            for (int i = 0; i < 1_000; i++) {
                CountDownLatch idleTask = new CountDownLatch(1);
                serial.execute(idleTask::countDown);
                require(idleTask.await(5, TimeUnit.SECONDS), "idle executor did not restart");
            }
        } finally {
            producers.shutdownNow();
            backing.shutdownNow();
            require(backing.awaitTermination(5, TimeUnit.SECONDS), "backing executor did not stop");
        }
    }

    private static void checkWorkerLocks() throws Exception {
        List<Thread> workers = new ArrayList<>();
        ExecutorManager manager = new ExecutorManager(4, worker -> {
            worker.setDaemon(true);
            workers.add(worker);
        });
        try {
            int taskCount = 8_000;
            AtomicIntegerArray active = new AtomicIntegerArray(4);
            AtomicInteger overlaps = new AtomicInteger();
            AtomicIntegerArray executions = new AtomicIntegerArray(taskCount);
            AtomicReference<Throwable> failure = new AtomicReference<>();
            LockToken[] tokens = {new LockToken() {}, new LockToken() {}, new LockToken() {}, new LockToken() {}};
            CountDownLatch done = new CountDownLatch(taskCount);
            for (int index = 0; index < taskCount; index++) {
                final int id = index;
                final int token = index % tokens.length;
                // Mix lock-free work, shared single locks, and overlapping lock pairs.
                final int lockCount = index % 3;
                final int second = (token + 1) % tokens.length;
                final LockToken[] locks = switch (lockCount) {
                    case 0 -> new LockToken[0];
                    case 1 -> new LockToken[] {tokens[token]};
                    default -> new LockToken[] {tokens[token], tokens[second]};
                };
                manager.schedule(new Task() {
                    @Override
                    public void run(Runnable releaseLocks) {
                        if (lockCount > 0 && active.incrementAndGet(token) != 1) overlaps.incrementAndGet();
                        if (lockCount > 1 && active.incrementAndGet(second) != 1) overlaps.incrementAndGet();
                        executions.incrementAndGet(id);
                        Thread.yield();
                        if (lockCount > 1) active.decrementAndGet(second);
                        if (lockCount > 0) active.decrementAndGet(token);
                        releaseLocks.run();
                        releaseLocks.run(); // Repeated releases must remain harmless.
                        done.countDown();
                    }

                    @Override public void propagateException(Throwable throwable) { failure.compareAndSet(null, throwable); }
                    @Override public LockToken[] lockTokens() { return locks; }
                    @Override public int priority() { return id % 16; }
                });
            }
            require(done.await(20, TimeUnit.SECONDS), "worker tasks did not finish");
            require(failure.get() == null, "worker failed: " + failure.get());
            require(overlaps.get() == 0, "tasks shared an exclusive lock");
            for (int i = 0; i < taskCount; i++) require(executions.get(i) == 1, "worker task did not execute exactly once");
        } finally {
            manager.shutdown();
            for (Thread worker : workers) {
                worker.join(5_000);
                require(!worker.isAlive(), "worker did not stop");
            }
        }
    }

    private static void checkDeferredReleasesAndFailures() throws Exception {
        List<Thread> workers = new ArrayList<>();
        // A single worker makes the queue barriers deterministic: passing a barrier
        // means every earlier task was either run or parked on an occupied lock.
        ExecutorManager manager = new ExecutorManager(1, worker -> {
            worker.setDaemon(true);
            workers.add(worker);
        });
        try {
            LockToken[] noLocks = new LockToken[0];
            LockToken[] sharedLock = {new LockToken() {}};
            AtomicReference<Throwable> unexpected = new AtomicReference<>();
            AtomicReference<Runnable> freeRelease = new AtomicReference<>();
            AtomicReference<Runnable> firstRelease = new AtomicReference<>();
            AtomicReference<Runnable> secondRelease = new AtomicReference<>();
            CountDownLatch secondStarted = new CountDownLatch(1);
            manager.schedule(task(noLocks, freeRelease::set, unexpected::set));
            manager.schedule(task(sharedLock, firstRelease::set, unexpected::set));
            manager.schedule(task(sharedLock, release -> {
                secondRelease.set(release);
                secondStarted.countDown();
            }, unexpected::set));
            workerBarrier(manager);
            require(freeRelease.get() != null && firstRelease.get() != null, "deferred tasks did not run");
            require(secondStarted.getCount() == 1, "returning from run released an asynchronous task's lock");

            // Invoke the retained lock-free callback from another thread after its
            // originating task has returned. It must not release a later task's locks.
            freeRelease.get().run();
            freeRelease.get().run();
            workerBarrier(manager);
            require(secondStarted.getCount() == 1, "lock-free callback released another task's lock");
            firstRelease.get().run();
            require(secondStarted.await(5, TimeUnit.SECONDS), "deferred lock release did not wake its waiter");

            CountDownLatch thirdRan = new CountDownLatch(1);
            manager.schedule(task(sharedLock, release -> {
                release.run();
                thirdRan.countDown();
            }, unexpected::set));
            firstRelease.get().run(); // Old callback must not release the second task's ownership.
            freeRelease.get().run();
            workerBarrier(manager);
            require(thirdRan.getCount() == 1, "stale callback released a successor's lock");
            secondRelease.get().run();
            secondRelease.get().run();
            require(thirdRan.await(5, TimeUnit.SECONDS), "second deferred release did not wake its waiter");

            for (LockToken[] locks : new LockToken[][] {noLocks, sharedLock}) {
                for (boolean releaseBeforeThrow : new boolean[] {false, true}) {
                    RuntimeException expected = new RuntimeException("intentional task failure");
                    AtomicReference<Throwable> propagated = new AtomicReference<>();
                    AtomicInteger reports = new AtomicInteger();
                    CountDownLatch successorRan = new CountDownLatch(1);
                    manager.schedule(task(locks, release -> {
                        if (releaseBeforeThrow) {
                            release.run();
                            release.run();
                        }
                        throw expected;
                    }, throwable -> {
                        propagated.set(throwable);
                        reports.incrementAndGet();
                    }));
                    manager.schedule(task(locks, release -> {
                        release.run();
                        successorRan.countDown();
                    }, unexpected::set));
                    require(successorRan.await(5, TimeUnit.SECONDS), "throwing task stranded its successor");
                    require(propagated.get() == expected && reports.get() == 1,
                            "task failure was not propagated exactly once");
                    require(expected.getSuppressed().length == 0, "exception cleanup failed or released locks twice");
                }
            }
            require(unexpected.get() == null, "unexpected deferred-task failure: " + unexpected.get());
        } finally {
            manager.shutdown();
            for (Thread worker : workers) {
                worker.join(5_000);
                require(!worker.isAlive(), "deferred-test worker did not stop");
            }
        }
    }

    private static Task task(LockToken[] locks, Consumer<Runnable> action, Consumer<Throwable> failure) {
        return new Task() {
            @Override public void run(Runnable releaseLocks) { action.accept(releaseLocks); }
            @Override public void propagateException(Throwable throwable) { failure.accept(throwable); }
            @Override public LockToken[] lockTokens() { return locks; }
            @Override public int priority() { return 0; }
        };
    }

    /**
     * Priorities at or above the starvation floor get every 16th dequeue even while higher
     * priorities keep the queue busy; priorities below the floor keep strict order.
     */
    private static void checkStarvationFloor() {
        DynamicPriorityQueue<Integer> strict = new DynamicPriorityQueue<>(8);
        for (int i = 0; i < 100; i++) strict.enqueue(10_000 + i, 7);
        for (int i = 0; i < 1000; i++) strict.enqueue(i, 1);
        for (int i = 0; i < 1000; i++) {
            require(strict.dequeue() == i, "without a floor the order is strict");
        }

        DynamicPriorityQueue<Integer> queue = new DynamicPriorityQueue<>(8);
        queue.setStarvationFloor(7);
        for (int i = 0; i < 100; i++) queue.enqueue(10_000 + i, 7);
        for (int i = 0; i < 50; i++) queue.enqueue(20_000 + i, 6);
        for (int i = 0; i < 1000; i++) queue.enqueue(i, 1);
        int nextHigh = 0;
        int nextLow = 10_000;
        for (int n = 1; n <= 960; n++) {
            int got = queue.dequeue();
            if (n % 16 == 0) {
                require(got == nextLow++, "every 16th dequeue serves the starved priority, oldest first");
            } else {
                require(got == nextHigh++, "other dequeues keep strict priority order");
            }
        }
        require(nextLow == 10_060 && nextHigh == 900, "60 starved and 900 urgent tasks served");
        // the remaining 100 urgent tasks, then priority 6 (below the floor, never served early), then the rest
        int served6 = 0;
        int served7 = 0;
        Integer got;
        boolean six = false;
        while ((got = queue.dequeue()) != null) {
            if (got >= 20_000) {
                six = true;
                require(nextHigh == 1000, "priority 6 waits for all urgent tasks");
                served6++;
            } else if (got >= 10_000) {
                served7++;
            } else {
                require(!six, "urgent tasks come before priority 6");
                nextHigh++;
            }
        }
        require(nextHigh == 1000 && served6 == 50 && served7 == 40 && queue.size() == 0, "queue drains completely");
    }

    /** A queue element that carries its own priority (the kind every real task is). */
    private static final class QueueEntry extends DynamicPriorityQueue.Entry {
        final int id;
        QueueEntry(int id) { this.id = id; }
    }

    private static void checkQueueEntries() throws Exception {
        // Elements that carry their priority behave like those kept in the queue's table: order,
        // the duplicate check, moving between priorities, and being found again after a move.
        DynamicPriorityQueue<QueueEntry> queue = new DynamicPriorityQueue<>(8);
        QueueEntry[] entries = new QueueEntry[40];
        for (int i = 0; i < entries.length; i++) {
            entries[i] = new QueueEntry(i);
            queue.enqueue(entries[i], 2 + i % 3);
        }
        try {
            queue.enqueue(entries[5], 1);
            throw new AssertionError("an element was queued twice");
        } catch (IllegalArgumentException expected) {
        }
        require(queue.contains(entries[5]) && queue.size() == 40 && queue.mayHaveElements(), "queued elements are counted");
        require(queue.changePriority(entries[39], 0), "a queued element moves to another priority");
        require(!queue.changePriority(entries[39], 0), "a move to the same priority is refused");
        require(queue.dequeue() == entries[39], "the moved element comes first");
        require(!queue.contains(entries[39]) && !queue.changePriority(entries[39], 3), "a taken element is in no queue");
        queue.enqueue(entries[39], 7); // may be queued again once taken
        int last = -1;
        int count = 0;
        for (QueueEntry got; (got = queue.dequeue()) != null; count++) {
            int priority = got == entries[39] ? 7 : 2 + got.id % 3;
            require(priority >= last, "elements come out in priority order");
            last = priority;
        }
        require(count == 40 && queue.size() == 0 && !queue.mayHaveElements(), "the queue drains: " + count);
        int[] counts = queue.taskCountSnapshot();
        for (int c : counts) require(c == 0, "an empty queue counts nothing");

        // Producers add while consumers take and a mover changes priorities: every element comes
        // out exactly once, whichever priority it ended at.
        final int total = 200_000;
        DynamicPriorityQueue<QueueEntry> shared = new DynamicPriorityQueue<>(64);
        shared.setStarvationFloor(47);
        AtomicIntegerArray taken = new AtomicIntegerArray(total);
        AtomicInteger takenCount = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        QueueEntry[] all = new QueueEntry[total];
        for (int i = 0; i < total; i++) all[i] = new QueueEntry(i);
        ArrayList<Thread> threads = new ArrayList<>();
        for (int p = 0; p < 3; p++) {
            final int offset = p;
            threads.add(new Thread(() -> {
                try {
                    Random random = new Random(offset);
                    for (int i = offset; i < total; i += 3) shared.enqueue(all[i], random.nextInt(64));
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }));
        }
        threads.add(new Thread(() -> {
            try {
                Random random = new Random(99);
                while (takenCount.get() < total && failure.get() == null) {
                    shared.changePriority(all[random.nextInt(total)], random.nextInt(64));
                }
            } catch (Throwable t) {
                failure.compareAndSet(null, t);
            }
        }));
        for (int c = 0; c < 3; c++) {
            threads.add(new Thread(() -> {
                try {
                    while (takenCount.get() < total && failure.get() == null) {
                        QueueEntry got = shared.dequeue();
                        if (got == null) {
                            Thread.onSpinWait();
                            continue;
                        }
                        require(taken.incrementAndGet(got.id) == 1, "an element came out twice");
                        takenCount.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
            }));
        }
        for (Thread thread : threads) {
            thread.setDaemon(true);
            thread.start();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        for (Thread thread : threads) {
            thread.join(Math.max(1L, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
        }
        if (failure.get() != null) throw new AssertionError("concurrent queue use failed", failure.get());
        require(takenCount.get() == total, "elements were lost between priorities: " + takenCount.get() + " of " + total);
        require(shared.dequeue() == null && !shared.mayHaveElements(), "the shared queue is empty at the end");
    }

    private static void checkPoolWakeups() throws Exception {
        // Workers park when they find no task and are woken by whoever adds one. A wake-up that
        // goes missing leaves a task sitting in the queue with every worker asleep, and nothing
        // shows it while more tasks keep arriving. So: small bursts from several threads, some
        // tasks adding tasks of their own, and after each burst nothing more is added until all of
        // it has run. Thousands of bursts, each short enough that the workers park in between.
        List<Thread> workers = new ArrayList<>();
        ExecutorManager manager = new ExecutorManager(6, worker -> {
            worker.setDaemon(true);
            workers.add(worker);
        });
        try {
            final int producers = 3;
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicInteger bursts = new AtomicInteger();
            CountDownLatch done = new CountDownLatch(producers);
            for (int p = 0; p < producers; p++) {
                final long seed = 0xb00L + p;
                Thread thread = new Thread(() -> {
                    try {
                        Random random = new Random(seed);
                        for (int burst = 0; burst < 4_000 && failure.get() == null; burst++) {
                            int tasks = 1 + random.nextInt(4);
                            int children = random.nextInt(3);
                            CountDownLatch ran = new CountDownLatch(tasks * (1 + children));
                            for (int i = 0; i < tasks; i++) {
                                int priority = random.nextInt(48);
                                manager.schedule(() -> {
                                    for (int c = 0; c < children; c++) manager.schedule(ran::countDown, priority);
                                    ran.countDown();
                                }, priority);
                            }
                            require(ran.await(10, TimeUnit.SECONDS), "a task was left in the queue with the workers asleep");
                            bursts.incrementAndGet();
                            if (random.nextInt(4) == 0) Thread.sleep(0, 200_000); // let every worker park
                        }
                    } catch (Throwable t) {
                        failure.compareAndSet(null, t);
                    } finally {
                        done.countDown();
                    }
                }, "pool-burst-" + p);
                thread.setDaemon(true);
                thread.start();
            }
            require(done.await(240, TimeUnit.SECONDS), "bursts did not finish: " + bursts.get());
            if (failure.get() != null) throw new AssertionError("pool wake-ups failed after " + bursts.get() + " bursts", failure.get());
        } finally {
            manager.shutdown();
            for (Thread worker : workers) {
                worker.join(5_000);
                require(!worker.isAlive(), "worker did not stop");
            }
        }
    }

    private static void checkQueueHandOver() throws Exception {
        // One element at a time: the producer adds the next only when the consumer has taken the
        // last, so the queue goes empty and non-empty on every element and each add meets the
        // consumer in the middle of finding the priority empty. An element left behind a cleared
        // bit stays there (nothing else is added), and the hand-over stops.
        for (int consumers = 1; consumers <= 2; consumers++) {
            DynamicPriorityQueue<QueueEntry> queue = new DynamicPriorityQueue<>(64);
            final int total = 400_000;
            AtomicInteger takenCount = new AtomicInteger();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            java.util.concurrent.atomic.AtomicBoolean stop = new java.util.concurrent.atomic.AtomicBoolean();
            ArrayList<Thread> threads = new ArrayList<>();
            for (int c = 0; c < consumers; c++) {
                Thread thread = new Thread(() -> {
                    while (!stop.get()) {
                        if (queue.dequeue() != null) {
                            takenCount.incrementAndGet();
                        }
                    }
                }, "hand-over-consumer-" + c);
                thread.setDaemon(true);
                thread.start();
                threads.add(thread);
            }
            try {
                for (int i = 0; i < total; i++) {
                    queue.enqueue(new QueueEntry(i), 15 + (i & 1));
                    long deadline = 0L;
                    for (int spins = 0; takenCount.get() != i + 1; spins++) {
                        Thread.onSpinWait();
                        if ((spins & 0xfffff) == 0xfffff) {
                            if (deadline == 0L) deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                            require(System.nanoTime() < deadline, "element " + i + " was left in the queue (" + consumers + " consumers)");
                        }
                    }
                }
            } finally {
                stop.set(true);
                for (Thread thread : threads) thread.join(5_000);
            }
            require(!queue.mayHaveElements() && queue.dequeue() == null, "the queue is empty after the hand-over");
        }
    }

    private static void checkPoolHandOver() throws Exception {
        // The same for the pool: one task at a time from one thread, the next only once the last
        // has run, so a worker goes to sleep after every task while the next is being added. A
        // task added in the gap between a worker finding nothing and counting itself asleep is
        // only found if the worker looks once more; missed, nothing else arrives to wake it.
        for (int workerCount = 1; workerCount <= 3; workerCount += 2) {
            List<Thread> workers = new ArrayList<>();
            ExecutorManager manager = new ExecutorManager(workerCount, worker -> {
                worker.setDaemon(true);
                workers.add(worker);
            });
            try {
                final int total = 300_000;
                AtomicInteger ran = new AtomicInteger();
                Runnable task = ran::incrementAndGet;
                for (int i = 0; i < total; i++) {
                    manager.schedule(task, 15 + (i & 3));
                    long deadline = 0L;
                    for (int spins = 0; ran.get() != i + 1; spins++) {
                        Thread.onSpinWait();
                        if ((spins & 0xfffff) == 0xfffff) {
                            if (deadline == 0L) deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                            require(System.nanoTime() < deadline, "task " + i + " was left in the queue with " + workerCount + " worker(s) asleep");
                        }
                    }
                }
            } finally {
                manager.shutdown();
                for (Thread worker : workers) {
                    worker.join(5_000);
                    require(!worker.isAlive(), "worker did not stop");
                }
            }
        }
    }

    private static StatusAdvancingScheduler<Integer, Object, Object, Object> plainScheduler(Executor background) {
        return new StatusAdvancingScheduler<>() {
            @Override protected Executor getBackgroundExecutor() { return background; }
            @Override protected Status getUnloadedStatus() { return Status.ALL[0]; }
            @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus,
                    KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                return new Object();
            }
            @Override protected ExceptionHandlingAction handleTransactionException(
                    ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                throw new AssertionError("unexpected scheduler failure", throwable);
            }
        };
    }

    private static void drain(ArrayDeque<Runnable> work) {
        int tasks = 0;
        while (!work.isEmpty()) {
            require(++tasks < 100_000, "scheduler never stopped scheduling work");
            work.removeFirst().run();
        }
    }

    private static void checkSettledTicketTicks() {
        // A ticket change on an item that is at its target and keeps it queues no tick; its callback
        // still runs, and every change of the target is still acted on, down to unloading.
        ArrayDeque<Runnable> work = new ArrayDeque<>();
        StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = plainScheduler(work::addLast);
        Object a = new Object(), b = new Object(), c = new Object(), d = new Object();
        AtomicInteger fired = new AtomicInteger();
        ItemHolder<Integer, Object, Object, Object> holder =
                scheduler.addTicket(7, a, Status.ALL[5], fired::incrementAndGet);
        drain(work);
        require(holder.getStatus() == Status.ALL[5] && fired.get() == 1, "first ticket reaches its status");

        scheduler.addTicket(7, b, Status.ALL[3], fired::incrementAndGet); // below the target
        require(fired.get() == 2, "a ticket for a reached status runs its callback at once");
        scheduler.addTicket(7, c, Status.ALL[5], fired::incrementAndGet); // at the target
        require(fired.get() == 3, "a ticket at the target runs its callback at once");
        if (StatusAdvancingScheduler.SKIP_SETTLED_TICKS) {
            require(work.isEmpty(), "settled ticket adds queue no tick");
        }
        drain(work);
        scheduler.removeTicket(7, ItemTicket.TicketType.EXTERNAL, b, Status.ALL[3]);
        scheduler.removeTicket(7, ItemTicket.TicketType.EXTERNAL, c, Status.ALL[5]);
        if (StatusAdvancingScheduler.SKIP_SETTLED_TICKS) {
            require(work.isEmpty(), "settled ticket removes queue no tick");
        }
        drain(work);
        require(holder.getStatus() == Status.ALL[5], "item keeps its status while a ticket holds it");

        scheduler.addTicket(7, d, Status.ALL[9], fired::incrementAndGet); // raises the target
        require(!work.isEmpty(), "raising the target queues a tick");
        drain(work);
        require(holder.getStatus() == Status.ALL[9] && fired.get() == 4, "raised target is reached");
        scheduler.removeTicket(7, ItemTicket.TicketType.EXTERNAL, d, Status.ALL[9]); // lowers it again
        require(!work.isEmpty(), "lowering the target queues a tick");
        drain(work);
        require(holder.getStatus() == Status.ALL[5], "item returns to the remaining ticket's status");
        scheduler.removeTicket(7, ItemTicket.TicketType.EXTERNAL, a, Status.ALL[5]);
        drain(work);
        require(scheduler.itemCount() == 0, "item unloads once its last ticket is gone");

        // The same while an upgrade is in flight: the item is parked in its upgrade to status 12.
        io.reactivex.rxjava3.subjects.CompletableSubject gate = io.reactivex.rxjava3.subjects.CompletableSubject.create();
        Status.upgradeGate = gate;
        try {
            AtomicInteger top = new AtomicInteger();
            AtomicInteger low = new AtomicInteger();
            holder = scheduler.addTicket(8, a, Status.ALL[12], top::incrementAndGet);
            drain(work);
            require(holder.getStatus() == Status.ALL[11] && top.get() == 0, "item waits in its upgrade to 12");
            scheduler.addTicket(8, b, Status.ALL[5], low::incrementAndGet);  // reached already
            require(low.get() == 1, "a ticket for a reached status runs its callback during an upgrade");
            scheduler.addTicket(8, c, Status.ALL[12], top::incrementAndGet); // the status being upgraded to
            require(top.get() == 0, "a ticket for the status in flight waits for it");
            if (StatusAdvancingScheduler.SKIP_SETTLED_TICKS) {
                require(work.isEmpty(), "ticket adds during an upgrade queue no tick");
            }
            drain(work);
            scheduler.removeTicket(8, ItemTicket.TicketType.EXTERNAL, b, Status.ALL[5]);
            if (StatusAdvancingScheduler.SKIP_SETTLED_TICKS) {
                require(work.isEmpty(), "ticket removes during an upgrade queue no tick");
            }
            drain(work);
            gate.onComplete();
            drain(work);
            require(holder.getStatus() == Status.ALL[12] && top.get() == 2, "both tickets at 12 get their callback");
            Status.upgradeGate = null;
            scheduler.removeTicket(8, ItemTicket.TicketType.EXTERNAL, c, Status.ALL[12]);
            scheduler.removeTicket(8, ItemTicket.TicketType.EXTERNAL, a, Status.ALL[12]);
            drain(work);
            require(scheduler.itemCount() == 0, "item unloads after an upgrade that tickets were changed during");

            // A target lowered while the upgrade is parked still queues its tick, and the item
            // ends at the remaining ticket's status.
            io.reactivex.rxjava3.subjects.CompletableSubject gate2 = io.reactivex.rxjava3.subjects.CompletableSubject.create();
            Status.upgradeGate = gate2;
            holder = scheduler.addTicket(9, a, Status.ALL[12], NO_CALLBACK);
            drain(work);
            scheduler.addTicket(9, b, Status.ALL[4], NO_CALLBACK);
            drain(work);
            scheduler.removeTicket(9, ItemTicket.TicketType.EXTERNAL, a, Status.ALL[12]); // target 12 -> 4
            require(!work.isEmpty(), "lowering the target during an upgrade queues a tick");
            drain(work);
            gate2.onComplete();
            drain(work);
            require(holder.getStatus() == Status.ALL[4], "item settles at the remaining ticket after the parked upgrade");
            scheduler.removeTicket(9, ItemTicket.TicketType.EXTERNAL, b, Status.ALL[4]);
            drain(work);
            require(scheduler.itemCount() == 0, "item unloads after a cancelled upgrade");
        } finally {
            Status.upgradeGate = null;
        }
    }

    private static final Runnable NO_CALLBACK = () -> { };

    private static void checkTicketChurn() throws Exception {
        // Threads add and remove tickets of random statuses on a few items while a pool runs the
        // ticks. A tick left out wrongly shows as a callback that never runs or an item that never unloads.
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = plainScheduler(pool);
            final int threads = 6;
            final int keys = 12;
            AtomicInteger pendingCallbacks = new AtomicInteger();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            CountDownLatch done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                final long seed = 0x7ea5L + t;
                Thread thread = new Thread(() -> {
                    try {
                        Random random = new Random(seed);
                        ArrayList<Object[]> held = new ArrayList<>();
                        for (int step = 0; step < 15_000; step++) {
                            if (held.size() < 6 && random.nextInt(3) != 0) {
                                int key = random.nextInt(keys);
                                int status = 1 + random.nextInt(9);
                                Object source = new Object();
                                CountDownLatch reached = new CountDownLatch(1);
                                pendingCallbacks.incrementAndGet();
                                scheduler.addTicket(key, source, Status.ALL[status], () -> {
                                    pendingCallbacks.decrementAndGet();
                                    reached.countDown();
                                });
                                held.add(new Object[] {key, status, source, reached});
                            } else if (!held.isEmpty()) {
                                Object[] ticket = held.remove(random.nextInt(held.size()));
                                // a held ticket's status must be reached, so its callback must run
                                require(((CountDownLatch) ticket[3]).await(20, TimeUnit.SECONDS),
                                        "a held ticket's callback never ran");
                                scheduler.removeTicket((Integer) ticket[0], ItemTicket.TicketType.EXTERNAL, ticket[2],
                                        Status.ALL[(Integer) ticket[1]]);
                            }
                        }
                        for (Object[] ticket : held) {
                            require(((CountDownLatch) ticket[3]).await(20, TimeUnit.SECONDS),
                                    "a held ticket's callback never ran");
                            scheduler.removeTicket((Integer) ticket[0], ItemTicket.TicketType.EXTERNAL, ticket[2],
                                    Status.ALL[(Integer) ticket[1]]);
                        }
                    } catch (Throwable e) {
                        failure.compareAndSet(null, e);
                    } finally {
                        done.countDown();
                    }
                }, "ticket-churn-" + t);
                thread.setDaemon(true);
                thread.start();
            }
            require(done.await(120, TimeUnit.SECONDS), "ticket churn did not finish");
            if (failure.get() != null) {
                throw new AssertionError("ticket churn failed", failure.get());
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            while (scheduler.itemCount() != 0 && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            require(scheduler.itemCount() == 0, "items never unloaded after their tickets were removed: " + scheduler.itemCount());
            require(pendingCallbacks.get() == 0, "ticket callbacks left pending: " + pendingCallbacks.get());
        } finally {
            pool.shutdownNow();
        }
    }

    private static void checkDependencySlots() throws Exception {
        // Items in a row with worldgen-like dependency rings, generated from several threads, then
        // released. Run with the dependency slots off and on: every item must reach its status
        // with its dependencies in place, the slot table must name the registered items, and
        // everything must unload afterwards.
        for (boolean slots : new boolean[] {false, true}) {
            RingStatus.slots = slots;
            ExecutorService pool = Executors.newFixedThreadPool(4);
            try {
                AtomicReference<Throwable> failure = new AtomicReference<>();
                StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = new StatusAdvancingScheduler<>() {
                    @Override protected Executor getBackgroundExecutor() { return pool; }
                    @Override protected RingStatus getUnloadedStatus() { return RingStatus.ALL[0]; }
                    @Override protected int dependencySlot(Integer item, Integer dependency) {
                        int d = dependency - item + 3;
                        return slots && d >= 0 && d < 7 ? d : -1;
                    }
                    @Override protected int dependencySlotCount() { return 7; }
                    @Override protected Integer dependencyKey(Integer item, int slot) { return item + slot - 3; }
                    @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                            ItemStatus<Integer, Object, Object> nextStatus,
                            KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                        try {
                            ItemHolder<Integer, Object, Object, ?>[] held = holder.dependencyHoldersBySlot(7);
                            for (KeyStatusPair<Integer, Object, Object> dependency : dependencies) {
                                int slot = dependency.slot();
                                int key = slot >= 0 ? holder.getKey() + slot - 3 : dependency.key();
                                ItemHolder<Integer, Object, Object, Object> registered = this.getHolder(key);
                                require(registered != null && registered.getStatus().ordinal() >= dependency.status().ordinal(),
                                        "a dependency is not in place when its dependent upgrades");
                                if (slot >= 0) {
                                    require(held != null && held[slot] == registered, "the slot table names another item");
                                }
                            }
                        } catch (Throwable t) {
                            failure.compareAndSet(null, t);
                        }
                        return new Object();
                    }
                    @Override protected ExceptionHandlingAction handleTransactionException(
                            ItemHolder<Integer, Object, Object, Object> holder,
                            ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                        failure.compareAndSet(null, throwable);
                        return ExceptionHandlingAction.MARK_BROKEN;
                    }
                };
                final int items = 160;
                final int threads = 4;
                CountDownLatch reached = new CountDownLatch(items);
                CountDownLatch requested = new CountDownLatch(threads);
                for (int t = 0; t < threads; t++) {
                    final int offset = t;
                    Thread thread = new Thread(() -> {
                        for (int key = offset; key < items; key += threads) {
                            scheduler.addTicket(key, RingStatus.ALL[9], reached::countDown);
                        }
                        requested.countDown();
                    }, "ring-request-" + t);
                    thread.setDaemon(true);
                    thread.start();
                }
                require(requested.await(30, TimeUnit.SECONDS), "requests did not finish");
                require(reached.await(60, TimeUnit.SECONDS), "items never reached their status (slots " + slots + "): "
                        + reached.getCount() + " left");
                if (failure.get() != null) {
                    throw new AssertionError("dependency ring failed (slots " + slots + ")", failure.get());
                }
                for (int key = 0; key < items; key++) {
                    scheduler.removeTicket(key, RingStatus.ALL[9]);
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (scheduler.itemCount() != 0 && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                require(scheduler.itemCount() == 0, "items never unloaded (slots " + slots + "): " + scheduler.itemCount());
                if (failure.get() != null) {
                    throw new AssertionError("dependency ring failed while unloading (slots " + slots + ")", failure.get());
                }
            } finally {
                pool.shutdownNow();
                RingStatus.slots = false;
            }
        }
    }

    /**
     * Like {@link Status}, with dependencies shaped like worldgen's: until an item has reached
     * status 5 that status needs the items within 2 at status 3, and status 8 needs the items
     * within 3 at status 6 and one far item at status 2. Once reached, a status needs nothing, so
     * the scheduler drops the ring after the upgrade as it does for a generated chunk. With
     * {@link #slots} the ring of status 5 is named by slot; the one of status 8 has an item
     * without a slot and so stays by key, and both kinds of ticket meet on the same items.
     */
    private record RingStatus(int ordinal) implements ItemStatus<Integer, Object, Object> {
        private static final RingStatus[] ALL = new RingStatus[16];
        private static volatile boolean slots;
        static {
            for (int i = 0; i < ALL.length; i++) ALL[i] = new RingStatus(i);
        }
        @SuppressWarnings("unchecked")
        private static final KeyStatusPair<Integer, Object, Object>[] SLOTTED_RING = new KeyStatusPair[] {
                new KeyStatusPair<>(-2, ALL[3], 1), new KeyStatusPair<>(-1, ALL[3], 2),
                new KeyStatusPair<>(1, ALL[3], 4), new KeyStatusPair<>(2, ALL[3], 5)};
        @Override public RingStatus[] getAllStatuses() { return ALL; }
        @Override public Completable upgradeToThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public Completable postUpgradeToThis(Object context) { return Completable.complete(); }
        @Override public Completable preDowngradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public Completable downgradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @SuppressWarnings("unchecked")
        @Override public KeyStatusPair<Integer, Object, Object>[] getDependencies(ItemHolder<Integer, Object, Object, ?> holder) {
            if (holder.getStatus().ordinal() >= this.ordinal) {
                return EMPTY_DEPENDENCIES;
            }
            int key = holder.getKey();
            if (this.ordinal == 5 && slots) {
                return SLOTTED_RING;
            }
            if (this.ordinal == 5) {
                return new KeyStatusPair[] {new KeyStatusPair<>(key - 2, ALL[3]), new KeyStatusPair<>(key - 1, ALL[3]),
                        new KeyStatusPair<>(key + 1, ALL[3]), new KeyStatusPair<>(key + 2, ALL[3])};
            }
            if (this.ordinal == 8) {
                return new KeyStatusPair[] {new KeyStatusPair<>(key - 3, ALL[6]), new KeyStatusPair<>(key - 2, ALL[6]),
                        new KeyStatusPair<>(key - 1, ALL[6]), new KeyStatusPair<>(key + 1, ALL[6]),
                        new KeyStatusPair<>(key + 2, ALL[6]), new KeyStatusPair<>(key + 3, ALL[6]),
                        new KeyStatusPair<>(key + 1000, ALL[2])};
            }
            return EMPTY_DEPENDENCIES;
        }
    }

    // ---- dependency tables by slot, on a grid shaped like the chunk system's ----

    private static int gridKey(int x, int z) { return (x + 100) * 1000 + (z + 100); }
    private static int gridX(int key) { return key / 1000 - 100; }
    private static int gridZ(int key) { return key % 1000 - 100; }
    private static final int GRID_RADIUS = 8;
    private static final int GRID_SIDE = 2 * GRID_RADIUS + 1;
    private static final int GRID_SLOTS = GRID_SIDE * GRID_SIDE;

    /**
     * A scheduler over grid positions whose statuses are {@link GridStatus}. With {@code slots} its
     * dependencies are named by their place in the 17 x 17 square around the item. Every context
     * made checks the item's dependencies: each must be registered, be the item the slot table
     * names, and be at its status. {@code dips} counts dependencies found one status short: an
     * item whose target fell can be given a ticket for the status it is just leaving, is counted
     * as reached, and comes back a moment later (upstream behaviour, the same without slots).
     */
    private static StatusAdvancingScheduler<Integer, Object, Object, Object> gridScheduler(
            Executor background, boolean slots, AtomicReference<Throwable> failure, AtomicInteger dips) {
        return new StatusAdvancingScheduler<>() {
            @Override protected Executor getBackgroundExecutor() { return background; }
            @Override protected GridStatus getUnloadedStatus() { return GridStatus.ALL[0]; }
            @Override protected int dependencySlot(Integer item, Integer dependency) {
                int dx = gridX(dependency) - gridX(item) + GRID_RADIUS;
                int dz = gridZ(dependency) - gridZ(item) + GRID_RADIUS;
                return slots && dx >= 0 && dx < GRID_SIDE && dz >= 0 && dz < GRID_SIDE ? dz * GRID_SIDE + dx : -1;
            }
            @Override protected int dependencySlotCount() { return GRID_SLOTS; }
            @Override protected int oppositeDependencySlot(int slot) { return GRID_SLOTS - 1 - slot; }
            @Override protected Integer dependencyKey(Integer item, int slot) {
                return gridKey(gridX(item) + slot % GRID_SIDE - GRID_RADIUS, gridZ(item) + slot / GRID_SIDE - GRID_RADIUS);
            }
            @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus,
                    KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                try {
                    ItemHolder<Integer, Object, Object, ?>[] held = slots ? holder.dependencyHoldersBySlot(GRID_SLOTS) : null;
                    for (KeyStatusPair<Integer, Object, Object> dependency : dependencies) {
                        int slot = dependency.slot();
                        require((slot >= 0) == slots, "a dependency array of the wrong kind");
                        int key = slot >= 0 ? this.dependencyKey(holder.getKey(), slot) : dependency.key();
                        ItemHolder<Integer, Object, Object, Object> registered = this.getHolder(key);
                        require(registered != null, "a dependency is not registered when its dependent runs");
                        if (slot >= 0) {
                            require(held != null && held[slot] == registered, "the slot table names another item");
                        }
                        int short_ = dependency.status().ordinal() - registered.getStatus().ordinal();
                        require(short_ <= 1, "a dependency is " + short_ + " statuses short when its dependent runs");
                        if (short_ == 1) dips.incrementAndGet();
                    }
                } catch (Throwable t) {
                    failure.compareAndSet(null, t);
                }
                return new Object();
            }
            @Override protected ExceptionHandlingAction handleTransactionException(
                    ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                failure.compareAndSet(null, throwable);
                return ExceptionHandlingAction.MARK_BROKEN;
            }
        };
    }

    /**
     * Statuses with dependencies shaped like a generating chunk's. To reach 4 an item needs the
     * 288 items within 8 at status 3; to reach 5 the same with the 8 next to it at 4; to reach 6
     * the same with those 8 at 5, and once at 6 it keeps the 8 next to it at 2 instead (some
     * tickets to give back, some to take); 7 needs the 8 next to it at 6 before and after; to
     * reach 8 it needs the 288 within 8 at status 3 once more, which an item that rested at 7
     * asks for while it holds only its near tickets, in arrays cut down to those.
     * {@link #slots} picks shared arrays named by slot, or arrays of keys made per item. An
     * upgrade to status 3 whose context is a {@link Completable} waits for it
     * ({@link #gatedGridScheduler}).
     */
    private record GridStatus(int ordinal) implements ItemStatus<Integer, Object, Object> {
        private static final GridStatus[] ALL = new GridStatus[12];
        private static volatile boolean slots;
        /** For each status, its dependencies before it is reached and after, as {dx, dz, status} triples. */
        private static final int[][][] BEFORE = new int[ALL.length][][];
        private static final int[][][] AFTER = new int[ALL.length][][];
        @SuppressWarnings("unchecked")
        private static final KeyStatusPair<Integer, Object, Object>[][] SLOTTED_BEFORE = new KeyStatusPair[ALL.length][];
        @SuppressWarnings("unchecked")
        private static final KeyStatusPair<Integer, Object, Object>[][] SLOTTED_AFTER = new KeyStatusPair[ALL.length][];
        static {
            for (int i = 0; i < ALL.length; i++) ALL[i] = new GridStatus(i);
            for (int i = 0; i < ALL.length; i++) {
                BEFORE[i] = new int[0][];
                AFTER[i] = new int[0][];
            }
            BEFORE[4] = square(GRID_RADIUS, 3, 3);
            BEFORE[5] = square(GRID_RADIUS, 3, 4);
            BEFORE[6] = square(GRID_RADIUS, 3, 5);
            AFTER[6] = square(1, 2, 2);
            BEFORE[7] = square(1, 6, 6);
            AFTER[7] = BEFORE[7];
            BEFORE[8] = square(GRID_RADIUS, 3, 3);
            for (int i = 0; i < ALL.length; i++) {
                SLOTTED_BEFORE[i] = slotted(BEFORE[i]);
                SLOTTED_AFTER[i] = BEFORE[i] == AFTER[i] ? SLOTTED_BEFORE[i] : slotted(AFTER[i]);
            }
        }
        private static int[][] square(int radius, int far, int near) {
            ArrayList<int[]> out = new ArrayList<>();
            for (int dx = -radius; dx <= radius; dx++) {
                for (int dz = -radius; dz <= radius; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    out.add(new int[] {dx, dz, Math.max(Math.abs(dx), Math.abs(dz)) <= 1 ? near : far});
                }
            }
            return out.toArray(int[][]::new);
        }
        @SuppressWarnings("unchecked")
        private static KeyStatusPair<Integer, Object, Object>[] slotted(int[][] offsets) {
            KeyStatusPair<Integer, Object, Object>[] out = new KeyStatusPair[offsets.length];
            for (int i = 0; i < out.length; i++) {
                int[] o = offsets[i];
                out[i] = new KeyStatusPair<>(o[0] * 100 + o[1], ALL[o[2]], (o[1] + GRID_RADIUS) * GRID_SIDE + o[0] + GRID_RADIUS);
            }
            return out;
        }
        @Override public GridStatus[] getAllStatuses() { return ALL; }
        @Override public Completable upgradeToThis(Object context, Cancellable cancellable) {
            return this.ordinal == 3 && context instanceof Completable gate ? gate : Completable.complete();
        }
        @Override public Completable postUpgradeToThis(Object context) { return Completable.complete(); }
        @Override public Completable preDowngradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public Completable downgradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        /** Half of the statuses go down the short way, half through the stages: 4 and 6 (with dependencies) and 1, 9 and 10. */
        @Override public boolean downgradeIsTrivial() { return this.ordinal == 4 || this.ordinal == 6 || this.ordinal == 1 || this.ordinal >= 9; }
        @SuppressWarnings("unchecked")
        @Override public KeyStatusPair<Integer, Object, Object>[] getDependencies(ItemHolder<Integer, Object, Object, ?> holder) {
            boolean reached = holder.getStatus().ordinal() >= this.ordinal;
            if (slots) {
                return (reached ? SLOTTED_AFTER : SLOTTED_BEFORE)[this.ordinal];
            }
            int[][] offsets = (reached ? AFTER : BEFORE)[this.ordinal];
            if (offsets.length == 0) return EMPTY_DEPENDENCIES;
            int x = gridX(holder.getKey());
            int z = gridZ(holder.getKey());
            KeyStatusPair<Integer, Object, Object>[] out = new KeyStatusPair[offsets.length];
            for (int i = 0; i < out.length; i++) {
                out[i] = new KeyStatusPair<>(gridKey(x + offsets[i][0], z + offsets[i][1]), ALL[offsets[i][2]]);
            }
            return out;
        }
    }

    /** A grid scheduler by slot in which the upgrade of {@code gatedKey} to status 3 waits for {@code gate[0]} while that is set. */
    private static StatusAdvancingScheduler<Integer, Object, Object, Object> gatedGridScheduler(
            Executor background, AtomicReference<Throwable> failure, AtomicInteger dips,
            int gatedKey, io.reactivex.rxjava3.subjects.CompletableSubject[] gate) {
        StatusAdvancingScheduler<Integer, Object, Object, Object> plain = gridScheduler(background, true, failure, dips);
        return new StatusAdvancingScheduler<>() {
            @Override protected Executor getBackgroundExecutor() { return background; }
            @Override protected GridStatus getUnloadedStatus() { return GridStatus.ALL[0]; }
            @Override protected int dependencySlot(Integer item, Integer dependency) { return plain.dependencySlot(item, dependency); }
            @Override protected int dependencySlotCount() { return GRID_SLOTS; }
            @Override protected Integer dependencyKey(Integer item, int slot) { return plain.dependencyKey(item, slot); }
            @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus,
                    KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                // the gate holds the item at status 2: its step to 3 is the one being made here
                if (holder.getKey() == gatedKey && nextStatus.ordinal() == 3 && holder.getStatus().ordinal() == 2 && gate[0] != null) {
                    return gate[0];
                }
                return new Object();
            }
            @Override protected ExceptionHandlingAction handleTransactionException(
                    ItemHolder<Integer, Object, Object, Object> holder,
                    ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                failure.compareAndSet(null, throwable);
                return ExceptionHandlingAction.MARK_BROKEN;
            }
        };
    }

    private static void checkSlotTables() {
        GridStatus.slots = true;
        try {
            ArrayDeque<Runnable> work = new ArrayDeque<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            AtomicInteger dips = new AtomicInteger();
            StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = gridScheduler(work::addLast, true, failure, dips);
            final int center = gridKey(0, 0);

            // One item to the top: it took the 288 items within 8, gave all but the 8 next to it
            // back, and its arrays were cut down to the slots between the first and last of those.
            // The 8 next to it stay at 6, and each of those keeps the 8 next to itself at 2.
            AtomicInteger fired = new AtomicInteger();
            ItemHolder<Integer, Object, Object, Object> holder = scheduler.addTicket(center, GridStatus.ALL[9], fired::incrementAndGet);
            drain(work);
            if (failure.get() != null) throw new AssertionError("grid item failed", failure.get());
            require(holder.getStatus() == GridStatus.ALL[9] && fired.get() == 1, "the grid item reaches its status");
            require(scheduler.itemCount() == 25, "the items within 2 stay: " + scheduler.itemCount());
            require(holder.slotTicketCount() == 16, "it keeps 8 tickets at 2 and 8 at 6: " + holder.slotTicketCount());
            int span = 2 * GRID_SIDE + 3;
            require(holder.slotArrayLength() == span, "its slot arrays cover " + holder.slotArrayLength() + " slots, not " + span);
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    ItemHolder<Integer, Object, Object, Object> near = scheduler.getHolder(gridKey(dx, dz));
                    require(near != null && near.getStatus() == GridStatus.ALL[6], "a near item is kept at 6");
                    require(near.slotTicketCount() == 8 && near.slotArrayLength() == span,
                            "a near item keeps the 8 next to it: " + near.slotTicketCount() + " tickets, " + near.slotArrayLength() + " slots");
                    require(holder.dependencyHoldersBySlot(GRID_SLOTS)[(dz + GRID_RADIUS) * GRID_SIDE + dx + GRID_RADIUS] == near,
                            "the cut-down table still names the near items by slot");
                }
            }
            // A third item rests at 7: its arrays are cut down to its near tickets. Going on to 9 it
            // needs the wide ring again (status 8), so the arrays grow back around the tickets it
            // holds, and are cut down once more when it rests at 9.
            final int rested = gridKey(30, 30);
            ItemHolder<Integer, Object, Object, Object> third = scheduler.addTicket(rested, "low", GridStatus.ALL[7], fired::incrementAndGet);
            drain(work);
            require(third.getStatus() == GridStatus.ALL[7] && third.slotTicketCount() == 16 && third.slotArrayLength() == span,
                    "an item resting at 7 keeps 16 near tickets in cut-down arrays: " + third.slotTicketCount() + ", " + third.slotArrayLength());
            scheduler.addTicket(rested, "high", GridStatus.ALL[9], fired::incrementAndGet);
            drain(work);
            if (failure.get() != null) throw new AssertionError("grid item failed after growing its arrays", failure.get());
            require(third.getStatus() == GridStatus.ALL[9] && fired.get() == 3, "the rested item goes on to 9");
            require(third.slotTicketCount() == 16 && third.slotArrayLength() == span,
                    "and is cut down again there: " + third.slotTicketCount() + ", " + third.slotArrayLength());
            for (int dx = -1; dx <= 1; dx++) {
                for (int dz = -1; dz <= 1; dz++) {
                    if (dx == 0 && dz == 0) continue;
                    require(third.dependencyHoldersBySlot(GRID_SLOTS)[(dz + GRID_RADIUS) * GRID_SIDE + dx + GRID_RADIUS]
                            == scheduler.getHolder(gridKey(30 + dx, 30 + dz)), "the arrays name the same near items after growing and shrinking");
                }
            }
            scheduler.removeTicket(rested, ItemTicket.TicketType.EXTERNAL, "low", GridStatus.ALL[7]);
            scheduler.removeTicket(rested, ItemTicket.TicketType.EXTERNAL, "high", GridStatus.ALL[9]);
            drain(work);
            require(scheduler.itemCount() == 25, "the third item and its neighbours unload: " + scheduler.itemCount());
            fired.set(1);

            // a second item two away shares near items with the first; then both go
            ItemHolder<Integer, Object, Object, Object> second = scheduler.addTicket(gridKey(2, 0), GridStatus.ALL[9], fired::incrementAndGet);
            drain(work);
            require(second.getStatus() == GridStatus.ALL[9] && fired.get() == 2, "a second grid item reaches its status");
            require(scheduler.itemCount() == 35, "the items within 2 of either stay: " + scheduler.itemCount());
            scheduler.removeTicket(center, GridStatus.ALL[9]);
            drain(work);
            require(scheduler.itemCount() == 25, "the first item and what only it kept unload: " + scheduler.itemCount());
            require(scheduler.getHolder(gridKey(-2, 0)) == null && scheduler.getHolder(gridKey(0, 0)).getStatus() == GridStatus.ALL[2],
                    "the first item is now one of the second's far neighbours");
            scheduler.removeTicket(gridKey(2, 0), GridStatus.ALL[9]);
            drain(work);
            require(scheduler.itemCount() == 0, "everything unloads: " + scheduler.itemCount());
            if (failure.get() != null) throw new AssertionError("grid item failed", failure.get());

            // A dependency held below its status: the dependent waits. A report that is not true
            // (late, for a ticket since given back) must not end the wait; the real one does.
            io.reactivex.rxjava3.subjects.CompletableSubject[] gate = {io.reactivex.rxjava3.subjects.CompletableSubject.create()};
            final int slow = gridKey(3, -2);
            final int slowSlot = (-2 + GRID_RADIUS) * GRID_SIDE + 3 + GRID_RADIUS;
            StatusAdvancingScheduler<Integer, Object, Object, Object> gated = gatedGridScheduler(work::addLast, failure, dips, slow, gate);
            holder = gated.addTicket(center, GridStatus.ALL[4], fired::incrementAndGet);
            drain(work);
            require(holder.getStatus() == GridStatus.ALL[3] && fired.get() == 2, "the dependent waits for its slow dependency");
            require(gated.getHolder(slow).getStatus() == GridStatus.ALL[2], "the slow dependency is held at 2");
            holder.slotDependencyReached(slowSlot, 3);
            holder.slotDependencyReached(slowSlot, 3);
            holder.slotDependencyReached(0, 3);    // one that is at its status already
            holder.slotDependencyReached(slowSlot, 9); // a status nothing is held for
            drain(work);
            require(holder.getStatus() == GridStatus.ALL[3] && fired.get() == 2, "an untrue report does not end the wait");
            gate[0].onComplete();
            drain(work);
            require(holder.getStatus() == GridStatus.ALL[4] && fired.get() == 3, "the dependent goes on once the dependency arrives");
            gated.removeTicket(center, GridStatus.ALL[4]);
            drain(work);
            require(gated.itemCount() == 0, "everything unloads after a wait: " + gated.itemCount());

            // The dependent's ticket goes while it waits: the upgrade is cancelled, its tickets
            // are given back, and the slow dependency, wanted by nobody, unloads once let go.
            gate[0] = io.reactivex.rxjava3.subjects.CompletableSubject.create();
            holder = gated.addTicket(center, GridStatus.ALL[5], fired::incrementAndGet);
            drain(work);
            require(holder.getStatus() == GridStatus.ALL[3], "the dependent waits again");
            gated.removeTicket(center, GridStatus.ALL[5]);
            drain(work);
            require(gated.getHolder(center) == null, "a cancelled dependent unloads");
            require(gated.itemCount() == 1, "only the slow dependency is left, in its upgrade: " + gated.itemCount());
            // asked for again while the old dependency is still on its way down
            holder = gated.addTicket(center, GridStatus.ALL[5], fired::incrementAndGet);
            drain(work);
            gate[0].onComplete();
            drain(work);
            require(holder.getStatus() == GridStatus.ALL[5] && fired.get() == 4, "a dependent asked for again gets there");
            gated.removeTicket(center, GridStatus.ALL[5]);
            drain(work);
            require(gated.itemCount() == 0, "everything unloads after a cancelled wait: " + gated.itemCount());
            if (failure.get() != null) throw new AssertionError("gated grid failed", failure.get());
        } finally {
            GridStatus.slots = false;
        }
    }

    private static void checkBrokenSlotDependency() {
        // checkBrokenDependencyBlocker with the dependencies named by slot: the item at (8, 8)
        // fails its upgrade to 3 and is broken. The item at (0, 0) needs it there to reach 4 and
        // parks at 3. The item at (-1, -1) and the other items next to it are too far from the
        // broken one to need it, but it needs (0, 0) at 4 to reach 5 and parks at 4. Nothing
        // touches the broken item's tickets for that, so only the periodic walk finds it. The
        // walks read the slot tickets instead of ticket objects, so they are checked again here.
        GridStatus.slots = true;
        java.io.PrintStream realErr = System.err;
        System.setErr(new java.io.PrintStream(new java.io.ByteArrayOutputStream())); // the failure is printed
        try {
            ArrayDeque<Runnable> work = new ArrayDeque<>();
            final int center = gridKey(0, 0);
            final int bad = gridKey(8, 8);
            RuntimeException upgradeFailure = new RuntimeException("intentional upgrade failure");
            StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = new StatusAdvancingScheduler<>() {
                @Override protected Executor getBackgroundExecutor() { return work::addLast; }
                @Override protected GridStatus getUnloadedStatus() { return GridStatus.ALL[0]; }
                @Override protected int dependencySlot(Integer item, Integer dependency) {
                    int dx = gridX(dependency) - gridX(item) + GRID_RADIUS;
                    int dz = gridZ(dependency) - gridZ(item) + GRID_RADIUS;
                    return dx >= 0 && dx < GRID_SIDE && dz >= 0 && dz < GRID_SIDE ? dz * GRID_SIDE + dx : -1;
                }
                @Override protected int dependencySlotCount() { return GRID_SLOTS; }
                @Override protected Integer dependencyKey(Integer item, int slot) {
                    return gridKey(gridX(item) + slot % GRID_SIDE - GRID_RADIUS, gridZ(item) + slot / GRID_SIDE - GRID_RADIUS);
                }
                @Override protected Object makeContext(ItemHolder<Integer, Object, Object, Object> holder,
                        ItemStatus<Integer, Object, Object> nextStatus,
                        KeyStatusPair<Integer, Object, Object>[] dependencies, boolean isUpgrade) {
                    if (holder.getKey() == bad && nextStatus == GridStatus.ALL[3] && holder.getStatus() == GridStatus.ALL[2]) {
                        throw upgradeFailure;
                    }
                    return new Object();
                }
                @Override protected ExceptionHandlingAction handleTransactionException(
                        ItemHolder<Integer, Object, Object, Object> holder,
                        ItemStatus<Integer, Object, Object> nextStatus, boolean isUpgrade, Throwable throwable) {
                    return ExceptionHandlingAction.MARK_BROKEN;
                }
            };
            int brokenBefore = ItemHolder.brokenItemCount();
            ItemHolder<Integer, Object, Object, Object> dependent = scheduler.addTicket(center, GridStatus.ALL[7], () -> { });
            drain(work);
            ItemHolder<Integer, Object, Object, Object> broken = scheduler.getHolder(bad);
            require(broken != null && (broken.getFlags() & ItemHolder.FLAG_BROKEN) != 0, "the slot dependency was not marked broken");
            require(broken.getStatus() == GridStatus.ALL[2], "the broken slot dependency is not at status 2");
            require(ItemHolder.brokenItemCount() == brokenBefore + 1, "broken item count did not rise by one");
            require(dependent.getStatus() == GridStatus.ALL[3], "the dependent is not parked below its broken slot dependency");
            // the tick that marked the dependency broken walked back to the dependent and failed it
            requireUnloaded(dependent.getFutureForStatus(GridStatus.ALL[7]));
            requireUnloaded(dependent.getFutureForStatus(GridStatus.ALL[4]));
            requireSucceeded(dependent.getFutureForStatus(GridStatus.ALL[3]));
            require(scheduler.findBrokenBlocker(center, GridStatus.ALL[7], 4096) == bad, "blocker not found through a slot dependency");
            require(scheduler.findBrokenBlocker(center, GridStatus.ALL[3], 4096) == null, "a reached status reported blocked");
            // an item that starts waiting on the stuck one afterwards is found by the periodic walk
            ItemHolder<Integer, Object, Object, Object> chained = scheduler.addTicket(gridKey(-1, -1), GridStatus.ALL[7], () -> { });
            ItemHolder<Integer, Object, Object, Object> healthy = scheduler.addTicket(gridKey(40, 40), GridStatus.ALL[7], () -> { });
            drain(work);
            require(chained.getStatus() == GridStatus.ALL[4] && !chained.getFutureForStatus(GridStatus.ALL[7]).isDone(),
                    "test premise: the chained item waits at 4 with its future pending, at " + chained.getStatus().ordinal());
            require(scheduler.failWaitersBehindBroken() == 1, "the periodic walk did not fail exactly the chained item");
            require(scheduler.failWaitersBehindBroken() == 0, "a second walk failed something again");
            requireUnloaded(chained.getFutureForStatus(GridStatus.ALL[7]));
            requireSucceeded(healthy.getFutureForStatus(GridStatus.ALL[7]));
            require(scheduler.findBrokenBlocker(gridKey(-1, -1), GridStatus.ALL[7], 4096) == bad, "blocker not found through a stuck item");
            require(scheduler.findBrokenBlocker(gridKey(40, 40), GridStatus.ALL[7], 4096) == null, "a healthy item reported blocked");
            // everything still unloads: the dependents let go, the broken item goes down and away
            scheduler.removeTicket(center, GridStatus.ALL[7]);
            scheduler.removeTicket(gridKey(-1, -1), GridStatus.ALL[7]);
            scheduler.removeTicket(gridKey(40, 40), GridStatus.ALL[7]);
            drain(work);
            require(scheduler.itemCount() == 0, "items stay after a broken slot dependency: " + scheduler.itemCount());
            require(ItemHolder.brokenItemCount() == brokenBefore, "the broken item count did not return");
        } finally {
            System.setErr(realErr);
            GridStatus.slots = false;
        }
    }

    private static void checkSlotGrid() throws Exception {
        // Threads take and give back tickets of random statuses on a small grid while a pool runs
        // the scheduler: upgrades wait on each other, are cancelled half way and start again.
        // Run by key and by slot. Whatever the order, a held ticket must get its callback, every
        // context must find its dependencies, nothing may be printed, and all must unload.
        java.io.PrintStream realErr = System.err;
        for (boolean slots : new boolean[] {false, true}) {
            GridStatus.slots = slots;
            java.io.ByteArrayOutputStream printed = new java.io.ByteArrayOutputStream();
            System.setErr(new java.io.PrintStream(printed, true));
            ExecutorService pool = Executors.newFixedThreadPool(6);
            try {
                AtomicReference<Throwable> failure = new AtomicReference<>();
                AtomicInteger dips = new AtomicInteger();
                StatusAdvancingScheduler<Integer, Object, Object, Object> scheduler = gridScheduler(pool, slots, failure, dips);
                final int threads = 6;
                final int side = 12;
                AtomicInteger waited = new AtomicInteger();
                CountDownLatch done = new CountDownLatch(threads);
                for (int t = 0; t < threads; t++) {
                    final long seed = 0x51075L + t;
                    Thread thread = new Thread(() -> {
                        try {
                            Random random = new Random(seed);
                            ArrayList<Object[]> held = new ArrayList<>();
                            for (int step = 0; step < 2_500 && failure.get() == null; step++) {
                                if (held.size() < 5 && random.nextInt(3) != 0) {
                                    int key = gridKey(random.nextInt(side), random.nextInt(side));
                                    int status = 1 + random.nextInt(9);
                                    Object source = new Object();
                                    CountDownLatch reached = new CountDownLatch(1);
                                    scheduler.addTicket(key, source, GridStatus.ALL[status], reached::countDown);
                                    held.add(new Object[] {key, status, source, reached});
                                } else if (!held.isEmpty()) {
                                    Object[] ticket = held.remove(random.nextInt(held.size()));
                                    if (random.nextInt(3) != 0) {
                                        // a held ticket's status must be reached, so its callback must run
                                        require(((CountDownLatch) ticket[3]).await(30, TimeUnit.SECONDS),
                                                "a held ticket's callback never ran");
                                        waited.incrementAndGet();
                                    } // else given back at once: whatever it started is cancelled
                                    scheduler.removeTicket((Integer) ticket[0], ItemTicket.TicketType.EXTERNAL, ticket[2],
                                            GridStatus.ALL[(Integer) ticket[1]]);
                                }
                            }
                            for (Object[] ticket : held) {
                                require(((CountDownLatch) ticket[3]).await(30, TimeUnit.SECONDS),
                                        "a held ticket's callback never ran");
                                scheduler.removeTicket((Integer) ticket[0], ItemTicket.TicketType.EXTERNAL, ticket[2],
                                        GridStatus.ALL[(Integer) ticket[1]]);
                            }
                        } catch (Throwable e) {
                            failure.compareAndSet(null, e);
                        } finally {
                            done.countDown();
                        }
                    }, "grid-churn-" + t);
                    thread.setDaemon(true);
                    thread.start();
                }
                require(done.await(300, TimeUnit.SECONDS), "grid churn did not finish (slots " + slots + ")");
                if (failure.get() != null) {
                    throw new AssertionError("grid churn failed (slots " + slots + ")", failure.get());
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (scheduler.itemCount() != 0 && System.nanoTime() < deadline) {
                    Thread.sleep(5);
                }
                require(scheduler.itemCount() == 0, "grid items never unloaded (slots " + slots + "): " + scheduler.itemCount());
                if (failure.get() != null) {
                    throw new AssertionError("grid churn failed while unloading (slots " + slots + ")", failure.get());
                }
                System.err.flush();
                require(printed.size() == 0, "the scheduler printed errors (slots " + slots + "):\n" + printed);
                System.out.println("grid churn, slots " + slots + ": " + waited.get() + " tickets waited for, "
                        + dips.get() + " dependencies seen one status short");
            } finally {
                pool.shutdownNow();
                System.setErr(realErr);
                GridStatus.slots = false;
            }
        }
    }

    private static void workerBarrier(ExecutorManager manager) throws InterruptedException {
        CountDownLatch barrier = new CountDownLatch(1);
        manager.schedule(barrier::countDown, 0);
        require(barrier.await(5, TimeUnit.SECONDS), "worker did not reach queue barrier");
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private record Status(int ordinal) implements ItemStatus<Integer, Object, Object> {
        private static final Status[] ALL = new Status[16];
        static {
            for (int i = 0; i < ALL.length; i++) ALL[i] = new Status(i);
        }
        @Override public Status[] getAllStatuses() { return ALL; }
        /** When set, the upgrade to status 12 waits for it (checkSettledTicketTicks). */
        private static volatile Completable upgradeGate;
        @Override public Completable upgradeToThis(Object context, Cancellable cancellable) {
            final Completable gate = upgradeGate;
            return this.ordinal == 12 && gate != null ? gate : Completable.complete();
        }
        @Override public Completable postUpgradeToThis(Object context) { return Completable.complete(); }
        @Override public Completable preDowngradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public Completable downgradeFromThis(Object context, Cancellable cancellable) { return Completable.complete(); }
        @Override public KeyStatusPair<Integer, Object, Object>[] getDependencies(ItemHolder<Integer, Object, Object, ?> holder) {
            return EMPTY_DEPENDENCIES;
        }
    }
}
