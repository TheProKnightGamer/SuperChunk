package dev.superchunk.com.ishland.flowsched.scheduler;

import dev.superchunk.com.ishland.flowsched.util.Assertions;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Collections;
import java.util.Set;

public class TicketSet<K, V, Ctx> {

    private static final VarHandle SETS = MethodHandles.arrayElementVarHandle(Set[].class);

    private final ItemStatus<K, V, Ctx> initialStatus;
    private final ObjectFactory objectFactory;
    /**
     * SuperChunk: a status gets its set with its first ticket. An item used to carry one concurrent
     * set per status from the start (17 for a chunk, about 2 KB), though tickets only ever arrive
     * for a few of them.
     */
    private final Set<ItemTicket<K, V, Ctx>>[] status2Tickets;
    private final int[] status2TicketsSize;
    private volatile int targetStatus = 0;
    /**
     * SuperChunk: the dependency tickets of items that keep this one by slot
     * ({@link StatusAdvancingScheduler#dependencySlot}): by status, a bit per slot (the slot says
     * whose the ticket is); null until the first. They are counted in
     * {@link #status2TicketsSize} like every other ticket. Not thread-safe: guarded by the
     * item's monitor, as the sizes are.
     */
    private long[][] slotBits;
    /** By status: the slot-ticket holders still to be told that it is reached; null entries mostly. */
    private SlotWaiting[] slotWaiting;

    public TicketSet(ItemStatus<K, V, Ctx> initialStatus, ObjectFactory objectFactory) {
        this.initialStatus = initialStatus;
        this.objectFactory = objectFactory;
        this.targetStatus = initialStatus.ordinal();
        ItemStatus<K, V, Ctx>[] allStatuses = initialStatus.getAllStatuses();
        this.status2Tickets = new Set[allStatuses.length];
        this.status2TicketsSize = new int[allStatuses.length];
        VarHandle.fullFence();
    }

    @SuppressWarnings("unchecked")
    private Set<ItemTicket<K, V, Ctx>> peekSet(int ordinal) {
        return (Set<ItemTicket<K, V, Ctx>>) SETS.getVolatile(this.status2Tickets, ordinal);
    }

    @SuppressWarnings("unchecked")
    private Set<ItemTicket<K, V, Ctx>> setFor(int ordinal) {
        Set<ItemTicket<K, V, Ctx>> set = this.peekSet(ordinal);
        if (set == null) {
            final Set<ItemTicket<K, V, Ctx>> created = this.objectFactory.createConcurrentSet();
            set = (Set<ItemTicket<K, V, Ctx>>) SETS.compareAndExchange(this.status2Tickets, ordinal, null, created);
            if (set == null) {
                set = created;
            }
        }
        return set;
    }

    public boolean checkAdd(ItemTicket<K, V, Ctx> ticket) {
        ItemStatus<K, V, Ctx> targetStatus = ticket.getTargetStatus();
        final boolean added = this.setFor(targetStatus.ordinal()).add(ticket);
        return added;
    }

    /**
     * Not thread-safe
     */
    public void addUnchecked(ItemTicket<K, V, Ctx> ticket) {
        final int ordinal = ticket.getTargetStatus().ordinal();
        this.status2TicketsSize[ordinal] ++;
        this.updateTargetStatus(ordinal);
    }

    public boolean checkRemove(ItemTicket<K, V, Ctx> ticket) {
        ItemStatus<K, V, Ctx> targetStatus = ticket.getTargetStatus();
        final Set<ItemTicket<K, V, Ctx>> set = this.peekSet(targetStatus.ordinal());
        final boolean removed = set != null && set.remove(ticket);
        return removed;
    }

    /**
     * Not thread-safe
     */
    public void removeUnchecked(ItemTicket<K, V, Ctx> ticket) {
        final int ordinal = ticket.getTargetStatus().ordinal();
        this.status2TicketsSize[ordinal] --;
        this.updateTargetStatus(ordinal);
    }

    private void updateTargetStatus(int changedStatus) {
        int target = this.targetStatus;
        if (changedStatus > target && this.status2TicketsSize[changedStatus] > 0) {
            target = changedStatus;
        } else {
            // Only losing the last ticket at the current maximum requires a scan. Most
            // dependency-ticket changes leave that maximum untouched.
            while (target > 0 && this.status2TicketsSize[target] <= 0) {
                target --;
            }
        }
        if (target != this.targetStatus) {
            this.targetStatus = target;
        }
    }

    /**
     * Not thread-safe
     */
    public ItemStatus<K, V, Ctx> getTargetStatus() {
        return this.initialStatus.getAllStatuses()[this.targetStatus];
    }

    /** The tickets asking for {@code status}, without the ones kept by slot (see {@link #slotSources}). */
    public Set<ItemTicket<K, V, Ctx>> getTicketsForStatus(ItemStatus<K, V, Ctx> status) {
        final Set<ItemTicket<K, V, Ctx>> set = this.peekSet(status.ordinal());
        return set != null ? set : Collections.emptySet();
    }

    void clear() {
        for (int i = 0; i < this.status2Tickets.length; i++) {
            final Set<ItemTicket<K, V, Ctx>> tickets = this.peekSet(i);
            if (tickets != null) {
                tickets.clear();
            }
        }

        VarHandle.fullFence();
    }

    void assertEmpty() {
        for (int i = 0; i < this.status2Tickets.length; i++) {
            final Set<ItemTicket<K, V, Ctx>> tickets = this.peekSet(i);
            Assertions.assertTrue(tickets == null || tickets.isEmpty());
            Assertions.assertTrue(this.status2TicketsSize[i] == 0);
        }
    }

    // ---- SuperChunk: dependency tickets by slot. All of it under the item's monitor. ----

    /**
     * The holders of slot tickets for one status that have not been told yet that it is reached,
     * with the slot this item has in each of them. Few and short-lived: most tickets are added
     * when the status is long reached.
     */
    static final class SlotWaiting {
        ItemHolder<?, ?, ?, ?>[] holders = new ItemHolder[4];
        int[] slots = new int[4];
        int count;
    }

    /** @return false when the ticket of that slot is there already */
    boolean addSlot(int ordinal, int slot, int slotCount) {
        long[][] all = this.slotBits;
        if (all == null) {
            all = this.slotBits = new long[this.status2TicketsSize.length][];
        }
        long[] bits = all[ordinal];
        if (bits == null) {
            bits = all[ordinal] = new long[(slotCount + 63) >>> 6];
        }
        final long bit = 1L << slot;
        final long word = bits[slot >>> 6];
        if ((word & bit) != 0L) {
            return false;
        }
        bits[slot >>> 6] = word | bit;
        this.status2TicketsSize[ordinal] ++;
        this.updateTargetStatus(ordinal);
        return true;
    }

    /** @return false when there is no ticket of that slot */
    boolean removeSlot(int ordinal, int slot) {
        final long[][] all = this.slotBits;
        final long[] bits = all != null ? all[ordinal] : null;
        final long bit = 1L << slot;
        if (bits == null || (bits[slot >>> 6] & bit) == 0L) {
            return false;
        }
        bits[slot >>> 6] &= ~bit;
        this.status2TicketsSize[ordinal] --;
        this.updateTargetStatus(ordinal);
        return true;
    }

    /** The ordinal of {@link #getTargetStatus()}. Not thread-safe. */
    int targetOrdinal() {
        return this.targetStatus;
    }

    /** Lists the holder of a slot ticket just added as waiting for {@code ordinal} to be reached. */
    void addWaiting(int ordinal, ItemHolder<?, ?, ?, ?> holder, int slotInHolder) {
        SlotWaiting[] all = this.slotWaiting;
        if (all == null) {
            all = this.slotWaiting = new SlotWaiting[this.status2TicketsSize.length];
        }
        SlotWaiting waiting = all[ordinal];
        if (waiting == null) {
            waiting = all[ordinal] = new SlotWaiting();
        }
        final int n = waiting.count;
        if (n == waiting.holders.length) {
            waiting.holders = java.util.Arrays.copyOf(waiting.holders, n * 2);
            waiting.slots = java.util.Arrays.copyOf(waiting.slots, n * 2);
        }
        waiting.holders[n] = holder;
        waiting.slots[n] = slotInHolder;
        waiting.count = n + 1;
    }

    /** Drops {@code holder} from the waiting list of {@code ordinal}, if it is on it. */
    void removeWaiting(int ordinal, ItemHolder<?, ?, ?, ?> holder) {
        final SlotWaiting[] all = this.slotWaiting;
        final SlotWaiting waiting = all != null ? all[ordinal] : null;
        if (waiting == null) {
            return;
        }
        for (int i = 0, n = waiting.count; i < n; i++) {
            if (waiting.holders[i] == holder) {
                waiting.holders[i] = waiting.holders[n - 1];
                waiting.slots[i] = waiting.slots[n - 1];
                waiting.holders[n - 1] = null;
                if (n == 1) {
                    all[ordinal] = null;
                } else {
                    waiting.count = n - 1;
                }
                return;
            }
        }
    }

    /** Takes the waiting list of {@code ordinal} out (the caller tells them); null when nobody waits. */
    SlotWaiting takeWaiting(int ordinal) {
        final SlotWaiting[] all = this.slotWaiting;
        final SlotWaiting waiting = all != null ? all[ordinal] : null;
        if (waiting != null) {
            all[ordinal] = null;
        }
        return waiting;
    }

    /** The slots that hold a ticket for {@code ordinal} (a copy; empty when there are none). */
    int[] slotSources(int ordinal) {
        final long[][] all = this.slotBits;
        final long[] bits = all != null ? all[ordinal] : null;
        if (bits == null) {
            return NO_SLOTS;
        }
        int count = 0;
        for (long word : bits) {
            count += Long.bitCount(word);
        }
        if (count == 0) {
            return NO_SLOTS;
        }
        final int[] slots = new int[count];
        int n = 0;
        for (int w = 0; w < bits.length; w++) {
            for (long word = bits[w]; word != 0L; word &= word - 1) {
                slots[n++] = (w << 6) + Long.numberOfTrailingZeros(word);
            }
        }
        return slots;
    }

    private static final int[] NO_SLOTS = new int[0];

}
