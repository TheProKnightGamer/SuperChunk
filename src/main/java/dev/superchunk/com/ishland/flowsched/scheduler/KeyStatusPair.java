package dev.superchunk.com.ishland.flowsched.scheduler;

import java.util.Objects;

@SuppressWarnings("ClassCanBeRecord")
public final class KeyStatusPair<K, V, Ctx> {
    private final K key;
    private final ItemStatus<K, V, Ctx> status;
    /**
     * SuperChunk: {@code -1}, or the dependency's slot as seen from the item that depends on it
     * ({@link StatusAdvancingScheduler#dependencySlot}). A pair with a slot names its dependency
     * by that slot alone and can be shared by every item: its key is not the dependency's key
     * (the chunk system keeps the offset from the item there) and
     * {@link StatusAdvancingScheduler#dependencyKey} gives the real one. All the pairs of one
     * dependency array have a slot, or none has.
     */
    private final int slot;

    public KeyStatusPair(K key, ItemStatus<K, V, Ctx> status) {
        this(key, status, -1);
    }

    public KeyStatusPair(K key, ItemStatus<K, V, Ctx> status, int slot) {
        this.key = key;
        this.status = status;
        this.slot = slot;
    }

    public int slot() {
        return slot;
    }

    public K key() {
        return key;
    }

    public ItemStatus<K, V, Ctx> status() {
        return status;
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == this) return true;
        if (obj == null || obj.getClass() != this.getClass()) return false;
        var that = (KeyStatusPair) obj;
        return Objects.equals(this.key, that.key) &&
               Objects.equals(this.status, that.status);
    }

    @Override
    public int hashCode() {
        // inlined Objects.hash(key, status)
        int result = 1;

        result = 31 * result + key.hashCode();
        result = 31 * result + status.hashCode();

        return result;
    }

    @Override
    public String toString() {
        return "KeyStatusPair[" +
               "key=" + key + ", " +
               "status=" + status + (slot >= 0 ? ", slot=" + slot : "") + ']';
    }

}
