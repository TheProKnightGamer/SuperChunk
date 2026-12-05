package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.structs;

import dev.superchunk.com.ishland.c2me.base.common.GlobalExecutors;
import io.reactivex.rxjava3.core.Scheduler;
import io.reactivex.rxjava3.schedulers.Schedulers;

import java.util.ArrayDeque;
import java.util.Queue;
import java.util.concurrent.Executor;

/**
 * Wave C: the real C2ME chunk-system executors — REPLACES the stage-2 port shim (which backed
 * {@code backingBackgroundExecutor}/{@code backgroundScheduler} with a mod-owned daemon pool
 * while the chunk system was absent). Public surface of the shim is preserved, so the GPU
 * prefetch pipelines ({@code GpuClimatePrefetch}/{@code GpuBatchPrefetch}
 * {@code observeOn(backgroundScheduler)}) recompile untouched; the consolidating
 * executor/scheduler + {@code CONSOLIDATING_QUEUE} come from neo verbatim.
 */
public class ChunkSystemExecutors {

    /**
     * Per-thread consolidation state. The entry is created once per thread and never removed:
     * the previous set/remove pairs allocated a map entry (and a deque) for every root task,
     * and every submission from outside a root allocated an entry just to remove it again.
     */
    public static final class Consolidation {
        /** The queue being drained on this thread, or {@code null} outside a consolidating root. */
        public Queue<Runnable> current;
        /** A drained deque kept for this thread's next root; never shared with another thread. */
        private ArrayDeque<Runnable> spare;
        /** SuperChunk: while a worker ends a generation step, what it queued for the background ({@link #beginDeferral}). */
        private ArrayDeque<Runnable> deferred;
    }

    /**
     * SuperChunk: kill switch for running the scheduler work a finished generation step causes on
     * the worker that finished it ({@code -Dsuperchunk.scheduler.inlineRoots=false}).
     */
    private static final boolean INLINE_ROOTS =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.scheduler.inlineRoots", "true"));

    /**
     * SuperChunk: opens a scope on a worker thread that has just finished a task. Until
     * {@link #endDeferral}, what this thread hands to the background executor is kept, and
     * {@code endDeferral} runs it right there as one consolidated batch.
     *
     * <p>A generation step ends by setting the chunk's status, which queues the chunk's next tick
     * and one for every chunk that waited on it. Each used to go to the shared queue as a task of
     * its own: an entry in the queue's tables, a wake-up of a parked worker if there was one,
     * and a second worker fetching it, to run a few microseconds of bookkeeping on data the
     * first worker still had in its cache. The worker that finished the step is free at that
     * point (its task is over and its locks are released), and scheduler work has the highest
     * priority in that queue anyway, so it would be the next thing some worker ran.
     *
     * <p>Only for the end of a task: work queued in the middle of one must not wait for the task
     * to end, since the task may be waiting for it.
     *
     * @return the scope to hand to {@link #endDeferral}, or null when none was opened (not a
     * worker thread, or already collecting)
     */
    public static Consolidation beginDeferral() {
        if (!INLINE_ROOTS || !(Thread.currentThread() instanceof dev.superchunk.com.ishland.flowsched.executor.WorkerThread)) {
            return null;
        }
        final Consolidation state = CONSOLIDATION.get();
        if (state.current != null || state.deferred != null) {
            return null;
        }
        state.deferred = state.spare != null ? state.spare : new ArrayDeque<>();
        state.spare = null;
        return state;
    }

    /** SuperChunk: see {@link #beginDeferral}; {@code state} is what that returned (null does nothing). */
    public static void endDeferral(Consolidation state) {
        if (state == null) {
            return;
        }
        final ArrayDeque<Runnable> runnables = state.deferred;
        state.deferred = null;
        if (!runnables.isEmpty()) {
            if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.ROOT_INLINE);
            state.current = runnables;
            try {
                while (!runnables.isEmpty()) {
                    try {
                        runnables.remove().run();
                    } catch (Throwable t) {
                        t.printStackTrace();
                    }
                }
            } finally {
                runnables.clear();
                state.current = null;
            }
        }
        state.spare = runnables;
    }

    public static final ThreadLocal<Consolidation> CONSOLIDATION = ThreadLocal.withInitial(Consolidation::new);

    public static final Executor backingBackgroundExecutor = GlobalExecutors.prioritizedScheduler.executor(15);
    public static final Scheduler backgroundScheduler = Schedulers.from(backingBackgroundExecutor);
    public static final Executor consolidatingBackgroundExecutor = command -> {
        final Consolidation state = CONSOLIDATION.get();
        Queue<Runnable> runnables = state.current;
        if (runnables == null) { // first entry
            runnables = state.deferred;
            if (runnables == null) {
                consolidatingRoot(command);
                return;
            }
        }
        runnables.add(command);
    };
    public static final Scheduler consolidatingBackgroundScheduler = Schedulers.from(consolidatingBackgroundExecutor);

    private static void consolidatingRoot(Runnable initialCommand) {
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.ROOT_QUEUED);
        backingBackgroundExecutor.execute(() -> {
            Consolidation state = CONSOLIDATION.get();
            if (state.current != null) {
                new Throwable("CONSOLIDATING_QUEUE leak").printStackTrace();
                try {
                    initialCommand.run();
                } catch (Throwable t) {
                    t.printStackTrace();
                }
                return;
            }

            ArrayDeque<Runnable> runnables = state.spare != null ? state.spare : new ArrayDeque<>();
            state.spare = null;
            state.current = runnables;
            runnables.add(initialCommand);
            try {
                while (!runnables.isEmpty()) {
                    try {
                        runnables.remove().run();
                    } catch (Throwable t) {
                        t.printStackTrace();
                    }
                }
            } finally {
                if (!runnables.isEmpty()) {
                    new Throwable("runnable leak").printStackTrace();
                    runnables.clear();
                }
                state.current = null;
                state.spare = runnables;
            }
        });
    }

}
