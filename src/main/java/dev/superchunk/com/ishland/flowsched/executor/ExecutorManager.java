package dev.superchunk.com.ishland.flowsched.executor;

import dev.superchunk.com.ishland.flowsched.structs.DynamicPriorityQueue;
import dev.superchunk.com.ishland.flowsched.util.Assertions;
import it.unimi.dsi.fastutil.objects.ReferenceArrayList;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;
import java.util.function.Consumer;

public class ExecutorManager {

    private final DynamicPriorityQueue<Task> globalWorkQueue;
    private final ConcurrentMap<LockToken, FreeableTaskList> lockListeners = new ConcurrentHashMap<>();
    private final WorkerThread[] workerThreads;
    public final Semaphore waitObj = new Semaphore(0);
    /**
     * SuperChunk: with {@link DynamicPriorityQueue#LEAN} a permit of {@link #waitObj} no longer
     * stands for one task. Workers take tasks for as long as there are any and only come here
     * when they find none; this counts the ones that are about to park or parked. A producer
     * reads it after adding its task and releases a permit only while fewer permits are out
     * than workers are waiting. So while every worker is busy, adding a task writes nothing
     * that all the others read; it used to be a semaphore release per task and an acquire per
     * task, all on one word.
     *
     * <p>No task is left behind: a worker counts itself in before it looks at the queue one
     * last time, and a producer adds its task before it reads the count, so one of the two
     * sees the other. A worker that wakes takes tasks until there are none, so one permit per
     * waiting worker is enough however many tasks arrived.
     */
    private final java.util.concurrent.atomic.AtomicInteger sleepers = new java.util.concurrent.atomic.AtomicInteger();
    private final boolean lean = DynamicPriorityQueue.LEAN;

    boolean lean() {
        return this.lean;
    }

    /** SuperChunk: a worker found no task: park until one may have arrived (see {@link #sleepers}). */
    void awaitWork() {
        this.sleepers.incrementAndGet();
        try {
            if (this.globalWorkQueue.mayHaveElements()) {
                return;
            }
            this.waitObj.acquireUninterruptibly();
        } finally {
            this.sleepers.decrementAndGet();
        }
    }

    /**
     * Creates a new executor manager.
     *
     * @param workerThreadCount the number of worker threads.
     */
    public ExecutorManager(int workerThreadCount) {
        this(workerThreadCount, thread -> {});
    }

    /**
     * Creates a new executor manager.
     *
     * @param workerThreadCount the number of worker threads.
     * @param threadInitializer the thread initializer.
     */
    public ExecutorManager(int workerThreadCount, Consumer<Thread> threadInitializer) {
        this(workerThreadCount, threadInitializer, 64);
    }

    /**
     * Creates a new executor manager.
     *
     * @param workerThreadCount the number of worker threads.
     * @param threadInitializer the thread initializer.
     * @param priorityCount the number of priorities.
     */
    public ExecutorManager(int workerThreadCount, Consumer<Thread> threadInitializer, int priorityCount) {
        globalWorkQueue = new DynamicPriorityQueue<>(priorityCount);
        workerThreads = new WorkerThread[workerThreadCount];
        for (int i = 0; i < workerThreadCount; i++) {
            final WorkerThread thread = new WorkerThread(this);
            threadInitializer.accept(thread);
            thread.start();
            workerThreads[i] = thread;
        }
    }

    /**
     * Attempt to lock the given tokens.
     * The caller should discard the task if this method returns false, as it reschedules the task.
     *
     * @return {@code true} if the lock is acquired, {@code false} otherwise.
     */
    boolean tryLock(Task task) {
        LockToken[] lockTokens = task.lockTokens();
        if (lockTokens.length == 0) return true;
        retry:
        while (true) {
            final FreeableTaskList listenerSet = new FreeableTaskList();
            for (int i = 0; i < lockTokens.length; i++) {
                LockToken token = lockTokens[i];
                final FreeableTaskList present = this.lockListeners.putIfAbsent(token, listenerSet);
                if (present != null) {
                    for (int j = 0; j < i; j++) {
                        this.lockListeners.remove(lockTokens[j], listenerSet);
                    }
                    callListeners(listenerSet); // synchronizes
                    synchronized (present) {
                        if (present.freed) {
                            continue retry;
                        } else {
                            present.add(task);
                        }
                    }
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Release the locks held by the given task.
     * @param task the task.
     */
    void releaseLocks(Task task) {
        FreeableTaskList expectedListeners = null;
        for (LockToken token : task.lockTokens()) {
            final FreeableTaskList listeners = this.lockListeners.remove(token);
            if (listeners != null) {
                if (expectedListeners == null) {
                    expectedListeners = listeners;
                } else {
                    Assertions.assertTrue(expectedListeners == listeners, "Inconsistent lock listeners");
                }
            } else {
                throw new IllegalStateException("Lock token " + token + " is not locked");
            }
        }
        if (expectedListeners != null) {
            callListeners(expectedListeners); // synchronizes
        }
    }

    private void callListeners(FreeableTaskList listeners) {
        synchronized (listeners) {
            listeners.freed = true;
            if (listeners.isEmpty()) return;
            for (Task listener : listeners) {
                this.schedule0(listener);
            }
        }
    }

    /**
     * Polls an executable task from the global work queue.
     * @return the task, or {@code null} if no task is executable.
     */
    Task pollExecutableTask() {
        Task task;
        while ((task = this.globalWorkQueue.dequeue()) != null) {
            if (this.tryLock(task)) {
                return task;
            }
        }
        return null;
    }

    DynamicPriorityQueue<Task> getGlobalWorkQueue() {
        return this.globalWorkQueue;
    }

    /**
     * SuperChunk: see {@link DynamicPriorityQueue#setStarvationFloor(int)}.
     */
    public void setStarvationFloor(int priority) {
        this.globalWorkQueue.setStarvationFloor(priority);
    }

    /**
     * SuperChunk player.latencyMetrics: weakly consistent per-priority depth snapshot of the
     * global work queue (index = priority), for the 1s [player-latency] queue-depth gauge.
     */
    public int[] getGlobalWorkQueueTaskCounts() {
        return this.globalWorkQueue.taskCountSnapshot();
    }

    /**
     * Shuts down the executor manager.
     */
    public void shutdown() {
        for (WorkerThread workerThread : workerThreads) {
            workerThread.shutdown();
        }
        this.waitObj.release(workerThreads.length * 128);
    }

    /**
     * Schedules a task.
     * @param task the task.
     */
    public void schedule(Task task) {
        schedule0(task);
    }

    private void schedule0(Task task) {
        this.globalWorkQueue.enqueue(task, task.priority());
        if (this.lean) {
            final int waiting = this.sleepers.get();
            if (waiting > 0 && this.waitObj.availablePermits() < waiting) {
                if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.WAKE);
                this.waitObj.release(1);
            }
            return;
        }
        if (dev.superchunk.diag.SchedStats.ENABLED && this.waitObj.hasQueuedThreads()) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.WAKE);
        this.waitObj.release(1);
    }

    /**
     * Schedules a runnable for execution with the given priority.
     *
     * @param runnable the runnable.
     * @param priority the priority.
     */
    public void schedule(Runnable runnable, int priority) {
        this.schedule(new SimpleTask(runnable, priority));
    }

    /**
     * Creates an executor that schedules runnables with the given priority.
     *
     * @param priority the priority.
     * @return the executor.
     */
    public Executor executor(int priority) {
        return runnable -> this.schedule(runnable, priority);
    }

    /**
     * Notifies the executor manager that the priority of the given task has changed.
     *
     * @param task the task.
     */
    public void notifyPriorityChange(Task task) {
        this.globalWorkQueue.changePriority(task, task.priority());
    }

    private static class FreeableTaskList extends ReferenceArrayList<Task> {

        private boolean freed = false;

    }

}
