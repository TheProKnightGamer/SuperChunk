package dev.superchunk.com.ishland.flowsched.structs;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * A priority queue with fixed number of priorities and allows changing priorities of elements.
 *
 * <p>SuperChunk: every element used to cost an entry in a shared hash table (put on the way in,
 * removed on the way out), a shared counter per priority written by every producer and every
 * consumer, and a third shared counter for the starvation floor. With a dozen workers all of
 * that is the same few cache lines passed from core to core: measured alone, a task that does
 * nothing cost 2.5 microseconds of CPU to hand over, and a pre-generation hands over 30 to 50
 * per chunk. Now:
 * <ul>
 *   <li>an element that extends {@link Entry} carries its own priority, so it needs no table
 *       (other elements still use it);</li>
 *   <li>which priorities have elements is one word of bits, written only when a priority
 *       becomes empty or stops being empty, instead of a count written on every operation;</li>
 *   <li>the starvation floor counts per thread.</li>
 * </ul>
 * Kill switch {@code -Dsuperchunk.scheduler.leanQueue=false} (also read by the executor).
 *
 * @param <E> the type of elements held in this collection
 */
public class DynamicPriorityQueue<E> {

    public static final boolean LEAN =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.scheduler.leanQueue", "true"));

    /**
     * SuperChunk: an element that keeps its place in the queue itself: the priority it is queued
     * at, or -1 while it is in no queue. It may be in one queue at a time.
     */
    public abstract static class Entry {
        private static final VarHandle QUEUED;

        static {
            try {
                QUEUED = MethodHandles.lookup().findVarHandle(Entry.class, "queuedPriority", int.class);
            } catch (ReflectiveOperationException e) {
                throw new ExceptionInInitializerError(e);
            }
        }

        @SuppressWarnings("unused") // through QUEUED
        private volatile int queuedPriority = -1;
    }

    private static final VarHandle NON_EMPTY;

    static {
        try {
            NON_EMPTY = MethodHandles.lookup().findVarHandle(DynamicPriorityQueue.class, "nonEmpty", long.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** Counts per priority; only kept without {@link #lean}. */
    private final AtomicIntegerArray taskCount;
    private final ConcurrentLinkedQueue<E>[] priorities;
    /** The priority of each queued element that is no {@link Entry} (all of them without {@link #lean}). */
    private final ConcurrentHashMap<E, Integer> priorityMap = new ConcurrentHashMap<>();
    /** Whether this queue works the new way: {@link #LEAN} and few enough priorities for one word. */
    private final boolean lean;
    /**
     * With {@link #lean}: bit p is set while priority p may have elements. An element is added
     * before its bit is set, and a consumer that finds a priority empty clears the bit and then
     * looks again, so a set bit can stand for an empty priority for a moment but an element is
     * never left behind a clear bit with nobody about to look.
     */
    @SuppressWarnings("unused") // through NON_EMPTY
    private volatile long nonEmpty;

    /**
     * SuperChunk: strict priority order starves the lowest priorities for as long as higher ones
     * keep arriving, and a queued task keeps everything it captured alive. Priorities at or above
     * this floor are therefore also served first on every {@link #STARVATION_PERIOD}th dequeue.
     * {@code Integer.MAX_VALUE} (the default) turns that off.
     */
    private volatile int starvationFloor = Integer.MAX_VALUE;
    private static final int STARVATION_PERIOD = 16; // power of two
    private final AtomicInteger dequeueCounter = new AtomicInteger();
    /** With {@link #lean}, each thread counts its own dequeues: one in sixteen either way. */
    private static final ThreadLocal<int[]> DEQUEUES = ThreadLocal.withInitial(() -> new int[1]);

    public DynamicPriorityQueue(int priorityCount) {
        this.lean = LEAN && priorityCount <= Long.SIZE;
        this.taskCount = this.lean ? null : new AtomicIntegerArray(priorityCount);
        //noinspection unchecked
        this.priorities = new ConcurrentLinkedQueue[priorityCount];
        for (int i = 0; i < priorityCount; i++) {
            this.priorities[i] = new ConcurrentLinkedQueue<>();
        }
    }

    public void enqueue(E element, int priority) {
        if (priority < 0 || priority >= priorities.length)
            throw new IllegalArgumentException("Priority out of range");
        if (this.lean && element instanceof Entry) {
            if (!Entry.QUEUED.compareAndSet((Entry) element, -1, priority))
                throw new IllegalArgumentException("Element already in queue");
        } else if (this.priorityMap.putIfAbsent(element, priority) != null) {
            throw new IllegalArgumentException("Element already in queue");
        }

        this.priorities[priority].add(element);
        if (this.lean) {
            this.setBit(priority);
        } else {
            this.taskCount.incrementAndGet(priority);
        }
        if (dev.superchunk.diag.SchedStats.ENABLED) dev.superchunk.diag.SchedStats.count(dev.superchunk.diag.SchedStats.ENQUEUE);
    }

    private void setBit(int priority) {
        final long bit = 1L << priority;
        long bits = this.nonEmpty;
        while ((bits & bit) == 0L && !NON_EMPTY.compareAndSet(this, bits, bits | bit)) {
            bits = this.nonEmpty;
        }
    }

    private void clearBit(int priority) {
        final long bit = 1L << priority;
        long bits = this.nonEmpty;
        while ((bits & bit) != 0L && !NON_EMPTY.compareAndSet(this, bits, bits & ~bit)) {
            bits = this.nonEmpty;
        }
    }

    // behavior is undefined when changing priority for one item concurrently
    public boolean changePriority(E element, int priority) {
        if (priority < 0 || priority >= priorities.length)
            throw new IllegalArgumentException("Priority out of range");

        if (this.lean && element instanceof Entry) {
            final Entry entry = (Entry) element;
            final int currentPriority = (int) Entry.QUEUED.getVolatile(entry);
            if (currentPriority == -1 || currentPriority == priority) {
                return false; // a clear failure
            }
            if (!this.priorities[currentPriority].remove(element)) {
                return false; // the element is dequeued while we are changing priority
            }
            // it is in no queue now, so nothing else can take it or move it until it is added again
            Entry.QUEUED.setVolatile(entry, priority);
            this.priorities[priority].add(element);
            this.setBit(priority);
            return true;
        }

        int currentPriority = this.priorityMap.getOrDefault(element, -1);
        if (currentPriority == -1 || currentPriority == priority) {
            return false; // a clear failure
        }
        final boolean removedFromQueue = this.priorities[currentPriority].remove(element);
        if (!removedFromQueue) {
            return false; // the element is dequeued while we are changing priority
        }
        if (!this.lean) this.taskCount.decrementAndGet(currentPriority);
        final Integer put = this.priorityMap.put(element, priority);
        final boolean changeSuccess = put != null && put == currentPriority;
        if (!changeSuccess) {
            return false; // something else may have called remove()
        }
        this.priorities[priority].add(element);
        if (this.lean) {
            this.setBit(priority);
        } else {
            this.taskCount.incrementAndGet(priority);
        }
        return true;
    }

    public void setStarvationFloor(int starvationFloor) {
        this.starvationFloor = starvationFloor;
    }

    public E dequeue() {
        final int floor = this.starvationFloor;
        if (this.lean) {
            if (floor < this.priorities.length) {
                final int[] dequeues = DEQUEUES.get();
                if ((++dequeues[0] & (STARVATION_PERIOD - 1)) == 0) {
                    // the starved priorities first, from the last one down to the floor
                    long bits = this.nonEmpty & (-1L << floor);
                    while (bits != 0L) {
                        final int i = Long.SIZE - 1 - Long.numberOfLeadingZeros(bits);
                        final E element = this.pollAt(i);
                        if (element != null) {
                            return element;
                        }
                        bits &= ~(1L << i);
                    }
                }
            }
            long bits = this.nonEmpty;
            while (bits != 0L) {
                final int i = Long.numberOfTrailingZeros(bits);
                final E element = this.pollAt(i);
                if (element != null) {
                    return element;
                }
                bits &= bits - 1;
            }
            return null;
        }
        if (floor < this.priorities.length
                && (this.dequeueCounter.incrementAndGet() & (STARVATION_PERIOD - 1)) == 0) {
            for (int i = this.priorities.length - 1; i >= floor; i --) {
                if (this.taskCount.get(i) == 0) continue;
                E element = priorities[i].poll();
                if (element != null) {
                    this.taskCount.decrementAndGet(i);
                    this.priorityMap.remove(element);
                    return element;
                }
            }
        }
        for (int i = 0; i < this.priorities.length; i ++) {
            if (this.taskCount.get(i) == 0) continue;
            E element = priorities[i].poll();
            if (element != null) {
                this.taskCount.decrementAndGet(i);
                this.priorityMap.remove(element);
                return element;
            }
        }
        return null;
    }

    /** With {@link #lean}: an element of priority {@code i}, or null after clearing its bit because it has none. */
    private E pollAt(int i) {
        final ConcurrentLinkedQueue<E> queue = this.priorities[i];
        while (true) {
            final E element = queue.poll();
            if (element != null) {
                if (element instanceof Entry) {
                    Entry.QUEUED.setVolatile((Entry) element, -1);
                } else {
                    this.priorityMap.remove(element);
                }
                return element;
            }
            this.clearBit(i);
            if (queue.isEmpty()) {
                return null;
            }
            // added between the poll and the clear, when its producer still saw the bit set
            this.setBit(i);
        }
    }

    /**
     * SuperChunk: false only when the queue was empty at some moment during the call. An element
     * added before the call is either seen, or being taken by a consumer that will not rest
     * before it has looked again.
     */
    public boolean mayHaveElements() {
        if (this.lean) {
            return this.nonEmpty != 0L;
        }
        for (int i = 0; i < this.priorities.length; i++) {
            if (this.taskCount.get(i) != 0) return true;
        }
        return false;
    }

    public boolean contains(E element) {
        if (this.lean && element instanceof Entry) {
            return (int) Entry.QUEUED.getVolatile((Entry) element) != -1;
        }
        return priorityMap.containsKey(element);
    }

    public void remove(E element) {
        if (this.lean && element instanceof Entry) {
            final int priority = (int) Entry.QUEUED.getAndSet((Entry) element, -1);
            if (priority != -1) {
                this.priorities[priority].remove(element); // best-effort
            }
            return;
        }
        final Integer remove = this.priorityMap.remove(element);
        if (remove == null) return;
        boolean removed = this.priorities[remove].remove(element); // best-effort
        if (removed && !this.lean) this.taskCount.decrementAndGet(remove);
    }

    public int size() {
        if (this.lean) {
            int size = 0;
            for (ConcurrentLinkedQueue<E> queue : this.priorities) {
                size += queue.size();
            }
            return size;
        }
        return priorityMap.size();
    }

    /**
     * SuperChunk player.latencyMetrics: weakly consistent snapshot of the queued-element count
     * per priority (index = priority). No locking, no effect on queue behavior. (With
     * {@link #lean} it walks the queues, so it is for a gauge read now and then, not a hot path.)
     */
    public int[] taskCountSnapshot() {
        final int[] counts = new int[this.priorities.length];
        for (int i = 0; i < counts.length; i++) {
            counts[i] = this.lean ? this.priorities[i].size() : this.taskCount.get(i);
        }
        return counts;
    }

}
