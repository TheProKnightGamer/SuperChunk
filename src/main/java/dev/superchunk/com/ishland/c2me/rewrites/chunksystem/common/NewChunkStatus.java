package dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common;

import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.Deferred;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDisk;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.ReadFromDiskAsync;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessible;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerAccessibleChunkSending;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerBlockTicking;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.ServerEntityTicking;
import dev.superchunk.com.ishland.c2me.rewrites.chunksystem.common.statuses.VanillaWorldGenerationDelegate;
import dev.superchunk.com.ishland.flowsched.scheduler.Cancellable;
import dev.superchunk.com.ishland.flowsched.scheduler.ItemHolder;
import dev.superchunk.com.ishland.flowsched.scheduler.ItemStatus;
import dev.superchunk.com.ishland.flowsched.scheduler.KeyStatusPair;
import io.reactivex.rxjava3.core.Completable;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.ArrayList;
import java.util.stream.IntStream;

/**
 * Represents the status of a chunk in the chunk system.
 *
 * @implNote Subclasses should be immutable and should not have any non-final fields.
 */
public abstract class NewChunkStatus implements ItemStatus<ChunkPos, ChunkState, ChunkLoadingContext> {

    public static final NewChunkStatus[] ALL_STATUSES;

    public static final NewChunkStatus NEW;
    public static final NewChunkStatus DEFERRED;
    public static final NewChunkStatus DISK;
    private static final NewChunkStatus[] VANILLA_WORLDGEN_PIPELINE;
    public static final NewChunkStatus SERVER_ACCESSIBLE;
    public static final NewChunkStatus SERVER_ACCESSIBLE_CHUNK_SENDING;
    public static final NewChunkStatus BLOCK_TICKING;
    public static final NewChunkStatus ENTITY_TICKING;
    public static final NewChunkStatus[] vanillaLevelToStatus;

    static {
        ArrayList<NewChunkStatus> statuses = new ArrayList<>();
        NEW = new NewChunkStatus(statuses.size(), ChunkStatus.EMPTY) {
            @Override
            public Completable upgradeToThis(ChunkLoadingContext context, Cancellable cancellable) {
                throw new UnsupportedOperationException();
            }

            @Override
            public Completable postUpgradeToThis(ChunkLoadingContext context) {
                return Completable.complete();
            }

            @Override
            public Completable preDowngradeFromThis(ChunkLoadingContext context, Cancellable cancellable) {
                return Completable.complete();
            }

            @Override
            public Completable downgradeFromThis(ChunkLoadingContext context, Cancellable cancellable) {
                throw new UnsupportedOperationException();
            }

            @Override
            public int toVanillaLevel() {
                return ChunkLevel.MAX_LEVEL + 1;
            }

            @Override
            public String toString() {
                return "unloaded";
            }
        };
        statuses.add(NEW);
        DEFERRED = new Deferred(statuses.size());
        statuses.add(DEFERRED);
        DISK = Config.asyncSerialization ? new ReadFromDiskAsync(statuses.size()) : new ReadFromDisk(statuses.size());
        statuses.add(DISK);
        VANILLA_WORLDGEN_PIPELINE = new NewChunkStatus[ChunkStatus.FULL.getIndex() + 1];
        for (ChunkStatus status : ChunkStatus.getStatusList()) {
            if (status == ChunkStatus.EMPTY) {
                VANILLA_WORLDGEN_PIPELINE[status.getIndex()] = DISK;
                continue;
            } else if (status == ChunkStatus.FULL) {
                continue;
            }

            final NewChunkStatus newChunkStatus = new VanillaWorldGenerationDelegate(statuses.size(), status);
            statuses.add(newChunkStatus);
            VANILLA_WORLDGEN_PIPELINE[status.getIndex()] = newChunkStatus;
        }
        SERVER_ACCESSIBLE = new ServerAccessible(statuses.size());
        statuses.add(SERVER_ACCESSIBLE);
        VANILLA_WORLDGEN_PIPELINE[ChunkStatus.FULL.getIndex()] = SERVER_ACCESSIBLE;
        SERVER_ACCESSIBLE_CHUNK_SENDING = new ServerAccessibleChunkSending(statuses.size());
        statuses.add(SERVER_ACCESSIBLE_CHUNK_SENDING);
        BLOCK_TICKING = new ServerBlockTicking(statuses.size());
        statuses.add(BLOCK_TICKING);
        ENTITY_TICKING = new ServerEntityTicking(statuses.size());
        statuses.add(ENTITY_TICKING);

        vanillaLevelToStatus = IntStream.range(0, ChunkLevel.MAX_LEVEL + 2)
                .mapToObj(NewChunkStatus::fromVanillaStatus0).toArray(NewChunkStatus[]::new);
        ALL_STATUSES = statuses.toArray(NewChunkStatus[]::new);
    }

    private static NewChunkStatus fromVanillaStatus0(int level) {
        return switch (ChunkLevel.fullStatus(level)) {
            case INACCESSIBLE -> {
                final ChunkStatus vanillaStatus = ChunkLevel.generationStatus(level);
                if (vanillaStatus == null || vanillaStatus == ChunkStatus.EMPTY) {
                    if (level > ChunkLevel.MAX_LEVEL) {
                        yield NEW;
                    } else {
                        yield DISK;
                    }
                } else {
                    yield VANILLA_WORLDGEN_PIPELINE[vanillaStatus.getIndex()];
                }
            }
            case FULL -> SERVER_ACCESSIBLE;
            case BLOCK_TICKING -> BLOCK_TICKING;
            case ENTITY_TICKING -> ENTITY_TICKING;
        };
    }

    public static NewChunkStatus fromVanillaLevel(int level) {
        if (vanillaLevelToStatus == null) { // special case for static initialization
            return fromVanillaStatus0(level);
        }
        return vanillaLevelToStatus[Mth.clamp(level, 0, vanillaLevelToStatus.length - 1)];
    }

    public static NewChunkStatus fromVanillaStatus(ChunkStatus status) {
        if (status == null) {
            return NEW;
        } else {
            return VANILLA_WORLDGEN_PIPELINE[status.getIndex()];
        }
    }

    private final int ordinal;
    private final ChunkStatus effectiveVanillaStatus;

    protected NewChunkStatus(int ordinal, ChunkStatus effectiveVanillaStatus) {
        this.ordinal = ordinal;
        this.effectiveVanillaStatus = effectiveVanillaStatus;
    }

    @Override
    public ItemStatus<ChunkPos, ChunkState, ChunkLoadingContext>[] getAllStatuses() {
        return ALL_STATUSES;
    }

    @Override
    public int ordinal() {
        return this.ordinal;
    }

    public ChunkStatus getEffectiveVanillaStatus() {
        return this.effectiveVanillaStatus;
    }

    public FullChunkStatus toChunkLevelType() {
        if (this.ordinal() < SERVER_ACCESSIBLE.ordinal()) return FullChunkStatus.INACCESSIBLE;
        if (this.ordinal() <= SERVER_ACCESSIBLE.ordinal()) return FullChunkStatus.FULL;
        if (this.ordinal() <= BLOCK_TICKING.ordinal()) return FullChunkStatus.BLOCK_TICKING;
        if (this.ordinal() <= ENTITY_TICKING.ordinal()) return FullChunkStatus.ENTITY_TICKING;
        throw new IncompatibleClassChangeError();
    }

    public int toVanillaLevel() {
        final FullChunkStatus chunkLevelType = this.toChunkLevelType();
        if (chunkLevelType == FullChunkStatus.INACCESSIBLE) {
            return ChunkLevel.byStatus(this.getEffectiveVanillaStatus());
        } else {
            return ChunkLevel.byStatus(chunkLevelType);
        }
    }

    @SuppressWarnings("unchecked")
    @Override
    public KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] getDependencies(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder) {
        return EMPTY_DEPENDENCIES;
    }

    /**
     * SuperChunk: kill switch for the dependency slots ({@code -Dsuperchunk.scheduler.dependencySlots=false}).
     * On, a chunk's dependencies are named by their place in the 17 x 17 square around it
     * ({@link #slotted}) and the scheduler keeps them in arrays; off, every dependency is a
     * position object in the scheduler's hash tables, as upstream.
     */
    public static final boolean DEPENDENCY_SLOTS =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.scheduler.dependencySlots", "true"));
    /** Vanilla's widest dependency is structure starts within 8 chunks. */
    public static final int DEPENDENCY_SLOT_RADIUS = 8;
    public static final int DEPENDENCY_SLOT_SIDE = 2 * DEPENDENCY_SLOT_RADIUS + 1;
    public static final int DEPENDENCY_SLOT_COUNT = DEPENDENCY_SLOT_SIDE * DEPENDENCY_SLOT_SIDE;

    /** The slot of the chunk at offset ({@code dx}, {@code dz}), or -1 when it is the chunk itself or beyond the square. */
    public static int dependencySlot(int dx, int dz) {
        final int x = dx + DEPENDENCY_SLOT_RADIUS;
        final int z = dz + DEPENDENCY_SLOT_RADIUS;
        return x >= 0 && x < DEPENDENCY_SLOT_SIDE && z >= 0 && z < DEPENDENCY_SLOT_SIDE && (dx | dz) != 0
                ? z * DEPENDENCY_SLOT_SIDE + x : -1;
    }

    /** Relative dependency arrays and their slotted twins, in pairs; replaced as a whole when one is added. */
    private static volatile Object[] slottedArrays = new Object[0];

    /**
     * SuperChunk: {@code relativeDependencies} (offsets from a chunk) with every pair carrying its
     * slot, or null when some offset has none. The result is one array per relative array, shared
     * by every chunk: the scheduler reads the slot and never the key, so nothing has to be made
     * per chunk. The few relative arrays there are (one or two per status) are told apart by
     * identity.
     */
    @SuppressWarnings("unchecked")
    protected static KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] slotted(KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] relativeDependencies) {
        Object[] known = slottedArrays;
        for (int i = 0; i < known.length; i += 2) {
            if (known[i] == relativeDependencies) {
                return (KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[]) known[i + 1];
            }
        }
        KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] slotted = new KeyStatusPair[relativeDependencies.length];
        for (int i = 0; i < slotted.length; i++) {
            final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext> pair = relativeDependencies[i];
            final int slot = dependencySlot(pair.key().x, pair.key().z);
            if (slot < 0) {
                slotted = null;
                break;
            }
            slotted[i] = new KeyStatusPair<>(pair.key(), pair.status(), slot);
        }
        synchronized (NewChunkStatus.class) {
            known = slottedArrays;
            final Object[] grown = java.util.Arrays.copyOf(known, known.length + 2);
            grown[known.length] = relativeDependencies;
            grown[known.length + 1] = slotted;
            slottedArrays = grown;
        }
        return slotted;
    }

    protected static KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] relativeToAbsoluteDependencies(ItemHolder<ChunkPos, ChunkState, ChunkLoadingContext, ?> holder, KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] relativeDependencies) {
        if (relativeDependencies.length == 0) return EMPTY_DEPENDENCIES;
        if (DEPENDENCY_SLOTS) {
            final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] slotted = slotted(relativeDependencies);
            if (slotted != null) {
                return slotted;
            }
        }
        final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext>[] dependencies = new KeyStatusPair[relativeDependencies.length];
        for (int i = 0; i < relativeDependencies.length; i++) {
            final KeyStatusPair<ChunkPos, ChunkState, ChunkLoadingContext> pair = relativeDependencies[i];
            dependencies[i] = new KeyStatusPair<>(new ChunkPos(pair.key().x + holder.getKey().x, pair.key().z + holder.getKey().z), pair.status());
        }
        return dependencies;
    }
}
