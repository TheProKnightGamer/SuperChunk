package dev.superchunk.worldgen;

import dev.superchunk.compat.PlainContainers;
import dev.superchunk.compat.LithiumBlockTracking;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import net.minecraft.util.BitStorage;
import net.minecraft.util.Mth;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The superflat layer fill, a layer at a time instead of a block at a time.
 *
 * <p><b>Why.</b> {@code FlatLevelSource.fillFromNoise} writes every block of every layer through
 * {@code ProtoChunk.setBlockState}, and updates the two worldgen heightmaps twice per block (once itself and
 * once inside {@code setBlockState}). For a tall preset that is most of the work of a chunk: a JFR profile of a
 * Tunnelers' Dream pregen (237 layers, 2026-12-02) put 48% of all worldgen thread time in that loop, a quarter
 * of it in {@code Heightmap.update}.
 *
 * <p><b>What.</b> Every chunk of a flat world gets the same column, so it is worked out once per generator and
 * world height ({@link Column}). For each layer, the block at x = 0, z = 0 is written with the section's own
 * {@code setBlockState}, exactly as the game writes it, and the other 255 entries of the layer get that
 * block's palette id in the bit storage directly. The section counters and Lithium's block-flag counters get
 * the same per-block increments the game's writes would make, and both heightmaps are set once.
 *
 * <p><b>Why identical.</b>
 * <ul>
 * <li>A layer is one block state at one y, so it is the 256 consecutive storage entries
 * {@code y * 256 .. y * 256 + 255}. The game writes them x-major from (0, 0); only the first write of a layer can
 * add a value to the palette, so only it can resize the container, and when it does, the layers below are
 * complete in both versions: the resize copies the same storage and builds the same palette. The other 255
 * writes find the value in the palette and change only their own entry, to the id the first one got.</li>
 * <li>Plain air layers are skipped. The game skips them in an all-air section ({@code ProtoChunk.setBlockState}
 * returns at once); in any other section air is already in the palette (a resize copies a section that still
 * has air in the rest of the layer) and every entry of the layer is still air, so the write changes nothing.</li>
 * <li>The game's counter arithmetic in {@code LevelChunkSection.setBlockState} for a write over air: one
 * non-empty block if the state is not empty, one ticking block if it also ticks randomly, one ticking fluid if
 * its fluid is not empty. (That is not what {@code recalcBlockCounts} computes for fluids, so the counters are
 * added, not recounted.)</li>
 * <li>Both heightmaps start all zero and get updates bottom-up, one block per y, so each column ends at one
 * above the highest layer that passes the heightmap's test; the scan-down branch of {@code Heightmap.update}
 * needs a second write at the same y and never runs. Every column is the same.</li>
 * </ul>
 * The fast path is taken only when that reasoning holds, checked before anything is written: a plain
 * {@code ProtoChunk} whose status adds only the two worldgen heightmaps, every section all air, both heightmaps
 * all zero, and the game's block-state palette strategy (so a layer is 256 consecutive entries). Otherwise the game's loop runs.
 *
 * <p><b>The layer list changes once.</b> The first time the world needs the biome's features,
 * {@code FlatLevelGeneratorSettings.adjustGenerationSettings} sets every layer that does not block motion (air, cave
 * air, structure void, plants without water...) to null in the generator's own list, and places those layers
 * with a fill-layer feature at the last decoration step instead, wherever there is still air. Fills running at
 * that moment, the game's and this one, see part of the list each; the feature makes the chunks the same after
 * decoration. The column is checked against the list on every fill, so it is rebuilt from the list with nulls
 * once that is done.
 *
 * <p>Kill switch {@code -Dsuperchunk.worldgen.flatFill=false}; verify mode
 * ({@code -Dsuperchunk.worldgen.flatFill.verify=true}) runs the game's loop on the chunk, fills a copy of its
 * sections this way, and compares palettes, storage, counters and heightmaps.
 */
public final class FlatFill {

    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("superchunk.worldgen.flatFill", "true"));
    public static final boolean VERIFY = Boolean.getBoolean("superchunk.worldgen.flatFill.verify");

    private static final Logger LOGGER = LoggerFactory.getLogger("SuperChunk-FlatFill");
    /** Game constants, in their own class so the storage helpers load without a booted game (FlatFillTest). */
    private static final class Game {
        static final BlockState AIR = Blocks.AIR.defaultBlockState();
        static final EnumSet<Heightmap.Types> WORLDGEN_HEIGHTMAPS =
                EnumSet.of(Heightmap.Types.OCEAN_FLOOR_WG, Heightmap.Types.WORLD_SURFACE_WG);
    }
    private static final int LAYER = 256;

    private static final AtomicLong FAST = new AtomicLong();
    private static final AtomicLong FALLBACK = new AtomicLong();
    private static final AtomicLong VERIFIED = new AtomicLong();
    private static final AtomicLong MISMATCHES = new AtomicLong();
    private static final AtomicLong SKIPPED = new AtomicLong();

    private FlatFill() {
    }

    /** The column of one layer list at one world height, shared by every chunk; never changed once built. */
    public static final class Column {
        final List<BlockState> source;
        final BlockState[] states;
        final int minY;
        final int height;
        /** Per layer: what one write of it over air adds to the section's three counters. */
        final boolean[] nonEmpty;
        final boolean[] ticking;
        final boolean[] fluid;
        /** First and last section with a layer to write, or -1 when there is none. */
        final int firstSection;
        final int lastSection;
        /** Raw data of the two heightmaps after the fill, or null where no layer passes (it stays all zero). */
        final long[] floorRaw;
        final long[] surfaceRaw;

        private Column(List<BlockState> source, int minY, int height) {
            this.source = source;
            this.minY = minY;
            this.height = height;
            int n = Math.min(height, source.size());
            this.states = new BlockState[n];
            this.nonEmpty = new boolean[n];
            this.ticking = new boolean[n];
            this.fluid = new boolean[n];
            int first = -1;
            int last = -1;
            int floorTop = -1;
            int surfaceTop = -1;
            var floorTest = Heightmap.Types.OCEAN_FLOOR_WG.isOpaque();
            var surfaceTest = Heightmap.Types.WORLD_SURFACE_WG.isOpaque();
            for (int i = 0; i < n; i++) {
                BlockState state = source.get(i);
                this.states[i] = state;
                if (state == null) {
                    continue;
                }
                if (floorTest.test(state)) {
                    floorTop = i;
                }
                if (surfaceTest.test(state)) {
                    surfaceTop = i;
                }
                if (state.is(Blocks.AIR)) {
                    continue;
                }
                this.nonEmpty[i] = !state.isEmpty();
                this.ticking[i] = this.nonEmpty[i] && state.isRandomlyTicking();
                this.fluid[i] = !state.getFluidState().isEmpty();
                if (first < 0) {
                    first = i >> 4;
                }
                last = i >> 4;
            }
            this.firstSection = first;
            this.lastSection = last;
            this.floorRaw = floorTop < 0 ? null : heightmapRaw(height, floorTop + 1);
            this.surfaceRaw = surfaceTop < 0 ? null : heightmapRaw(height, surfaceTop + 1);
        }

        /** True when this column was built from exactly these layers for this world height. */
        boolean matches(List<BlockState> layers, int minY, int height) {
            if (layers != this.source || minY != this.minY || height != this.height
                    || Math.min(height, layers.size()) != this.states.length) {
                return false;
            }
            for (int i = 0; i < this.states.length; i++) {
                if (layers.get(i) != this.states[i]) {
                    return false;
                }
            }
            return true;
        }

        private static long[] heightmapRaw(int height, int value) {
            // Heightmap's own storage: Mth.ceillog2(height + 1) bits for each of 256 columns
            SimpleBitStorage storage = new SimpleBitStorage(Mth.ceillog2(height + 1), 256);
            for (int i = 0; i < 256; i++) {
                storage.set(i, value);
            }
            return storage.getRaw();
        }
    }

    /**
     * The column for these layers and this chunk's height: {@code cached} when it still matches, else a new one,
     * or null when the chunk's height cannot use one (a minimum build height that is not a multiple of 16).
     */
    public static Column column(Column cached, List<BlockState> layers, ChunkAccess chunk) {
        int minY = chunk.getMinBuildHeight();
        int height = chunk.getHeight();
        if ((minY & 15) != 0 || (height & 15) != 0) {
            return null;
        }
        if (cached != null && cached.matches(layers, minY, height)) {
            return cached;
        }
        Column column = new Column(layers, minY, height);
        LOGGER.info("[SuperChunk-FlatFill] superflat layer fill: {} layers, sections {} to {}", column.states.length,
                column.firstSection, column.lastSection);
        return column;
    }

    /**
     * Null when the game's loop on {@code chunk} would do exactly what {@link #fill} does (see the class comment),
     * else why not. Creates the two worldgen heightmaps if missing, as the game's fill does first.
     */
    public static String ineligible(ChunkAccess chunk, Column column) {
        if (chunk.getClass() != ProtoChunk.class) {
            return "chunk class " + chunk.getClass().getName();
        }
        if (!Game.WORLDGEN_HEIGHTMAPS.equals(((ProtoChunk) chunk).getPersistedStatus().heightmapsAfter())) {
            return "status " + ((ProtoChunk) chunk).getPersistedStatus();
        }
        if (LithiumBlockTracking.directWritesUnsafe()) {
            return "Lithium block tracking cannot be kept up to date";
        }
        LevelChunkSection[] sections = chunk.getSections();
        if (sections.length != column.height >> 4) {
            return sections.length + " sections for height " + column.height;
        }
        for (int s = 0; s < sections.length; s++) {
            LevelChunkSection section = sections[s];
            PalettedContainer<BlockState> states = section.states;
            if (!PlainContainers.plain(states)) {
                return "section " + s + " keeps its blocks outside the palette storage (" + states.getClass().getName() + ")";
            }
            if (section.nonEmptyBlockCount != 0 || section.tickingBlockCount != 0 || section.tickingFluidCount != 0
                    || states.strategy != PalettedContainer.Strategy.SECTION_STATES || states.maybeHas(state -> state != Game.AIR)) {
                return "section " + s + " is not empty";
            }
        }
        if (!allZero(chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG).getRawData())
                || !allZero(chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG).getRawData())) {
            return "a worldgen heightmap is not empty";
        }
        return null;
    }

    /** Counts a chunk left to the game's loop, and logs the first. */
    public static void fellBack(ChunkAccess chunk, String why) {
        if (FALLBACK.incrementAndGet() == 1) {
            LOGGER.info("[SuperChunk-FlatFill] first chunk left to the game's layer loop ({}): {}", chunk.getPos(), why);
        }
    }

    /** The layer fill of {@code chunk}; false (and nothing changed) when the game's loop must run instead. */
    public static boolean fill(ChunkAccess chunk, Column column) {
        String why = ineligible(chunk, column);
        if (why != null) {
            fellBack(chunk, why);
            return false;
        }
        LevelChunkSection[] sections = chunk.getSections();
        for (int s = column.firstSection; s >= 0 && s <= column.lastSection; s++) {
            fillSection(sections[s], column, s);
        }
        if (column.floorRaw != null) {
            chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.OCEAN_FLOOR_WG)
                    .setRawData(chunk, Heightmap.Types.OCEAN_FLOOR_WG, column.floorRaw);
        }
        if (column.surfaceRaw != null) {
            chunk.getOrCreateHeightmapUnprimed(Heightmap.Types.WORLD_SURFACE_WG)
                    .setRawData(chunk, Heightmap.Types.WORLD_SURFACE_WG, column.surfaceRaw);
        }
        FAST.incrementAndGet();
        return true;
    }

    /** Section {@code s} of the column into an all-air {@code section}. */
    static void fillSection(LevelChunkSection section, Column column, int s) {
        int nonEmpty = 0;
        int ticking = 0;
        int fluid = 0;
        int from = s << 4;
        int to = Math.min(from + 16, column.states.length);
        for (int i = from; i < to; i++) {
            BlockState state = column.states[i];
            if (state == null || state.is(Blocks.AIR)) {
                continue;
            }
            int dy = i - from;
            // the game's own write for the first block of the layer: palette growth, counters, other hooks
            section.setBlockState(0, dy, 0, state);
            fillRestOfLayer(section.states, dy);
            int rest = LAYER - 1;
            if (column.nonEmpty[i]) {
                nonEmpty += rest;
                if (column.ticking[i]) {
                    ticking += rest;
                }
            }
            if (column.fluid[i]) {
                fluid += rest;
            }
            if (LithiumBlockTracking.active()) {
                LithiumBlockTracking.trackBulk(section, state, Game.AIR, rest);
            }
        }
        section.nonEmptyBlockCount += (short) nonEmpty;
        section.tickingBlockCount += (short) ticking;
        section.tickingFluidCount += (short) fluid;
    }

    /**
     * Entries {@code dy * 256 + 1 .. dy * 256 + 255} of a 16 x 16 x 16 container get the id of entry
     * {@code dy * 256}: what {@code getAndSetUnchecked} of that entry's value at each of them would leave, since
     * the value is in the palette already.
     */
    public static void fillRestOfLayer(PalettedContainer<?> container, int dy) {
        BitStorage storage = container.data.storage();
        int base = dy * LAYER;
        int id = storage.get(base);
        fillRange(storage, base + 1, base + LAYER, id);
    }

    /** Entries {@code from} (inclusive) to {@code to} (exclusive) of {@code storage} set to {@code id}. */
    static void fillRange(BitStorage storage, int from, int to, int id) {
        if (!(storage instanceof SimpleBitStorage simple)) {
            for (int i = from; i < to; i++) {
                storage.set(i, id);
            }
            return;
        }
        int bits = simple.getBits();
        int perWord = 64 / bits;
        long[] raw = simple.getRaw();
        int i = from;
        while (i < to && i % perWord != 0) {
            simple.set(i++, id);
        }
        if (to - i >= perWord) {
            long mask = (1L << bits) - 1L;
            long word = 0L;
            for (int k = 0; k < perWord; k++) {
                word |= ((long) id & mask) << (k * bits);
            }
            // the bits above the last entry of a word belong to no entry; set() never touches them
            long used = perWord * bits == 64 ? -1L : (1L << (perWord * bits)) - 1L;
            for (; to - i >= perWord; i += perWord) {
                int w = i / perWord;
                raw[w] = (raw[w] & ~used) | word;
            }
        }
        while (i < to) {
            simple.set(i++, id);
        }
    }

    // ---- verify mode -----------------------------------------------------------------------------------------

    /**
     * After the game's loop has filled {@code chunk}: fill fresh copies of its sections this way and compare
     * them, and the expected heightmaps, with what the game made.
     */
    public static void verify(ChunkAccess chunk, Column column) {
        String diff = compareAll(chunk, column);
        long checked = VERIFIED.incrementAndGet();
        if (!diff.isEmpty() && MISMATCHES.incrementAndGet() <= 10) {
            LOGGER.error("[SuperChunk-FlatFill] VERIFY MISMATCH in chunk {} (status {}):{}", chunk.getPos(),
                    chunk.getPersistedStatus(), diff);
        }
        if (checked == 1 || (checked & 1023) == 0) {
            LOGGER.info("[SuperChunk-FlatFill] verify: chunks={} mismatches={} skipped={} {}", checked,
                    MISMATCHES.get(), SKIPPED.get(), stats());
        }
    }

    /**
     * Verify mode, after the game's loop: true when the layer list held {@code before} all through it and the
     * column was built from that list. False when the game changed the list meanwhile: the first time the world
     * needs the biome's features, {@code FlatLevelGeneratorSettings.adjustGenerationSettings} sets every layer that
     * does not block motion to null in the shared list and places those layers with a fill-layer feature at the
     * last decoration step instead. A fill running in that moment sees part of each, so there is no single list to
     * compare it with. (The fill-layer feature places those layers wherever there is still air, so the chunk
     * ends up the same either way.)
     */
    public static boolean listHeldDuring(ChunkAccess chunk, Column column, List<BlockState> layers, Object[] before) {
        boolean held = column.matches(layers, chunk.getMinBuildHeight(), chunk.getHeight())
                && before.length == layers.size();
        for (int i = 0; held && i < column.states.length; i++) {
            held = before[i] == column.states[i];
        }
        if (!held && SKIPPED.incrementAndGet() == 1) {
            LOGGER.info("[SuperChunk-FlatFill] verify: skipped chunk {}, filled while the game was moving the layers "
                    + "that do not block motion into its fill-layer feature (once per world start)", chunk.getPos());
        }
        return held;
    }

    private static String compareAll(ChunkAccess chunk, Column column) {
        LevelChunkSection[] sections = chunk.getSections();
        StringBuilder diff = new StringBuilder();
        for (int s = 0; s < sections.length; s++) {
            LevelChunkSection game = sections[s];
            LevelChunkSection ours = new LevelChunkSection(
                    new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Game.AIR, PalettedContainer.Strategy.SECTION_STATES),
                    game.getBiomes());
            if (s >= column.firstSection && s <= column.lastSection && column.firstSection >= 0) {
                fillSection(ours, column, s);
            }
            compareSection(s, game, ours, diff);
        }
        compareHeightmap(chunk, Heightmap.Types.OCEAN_FLOOR_WG, column.floorRaw, diff);
        compareHeightmap(chunk, Heightmap.Types.WORLD_SURFACE_WG, column.surfaceRaw, diff);
        return diff.toString();
    }

    private static void compareSection(int s, LevelChunkSection game, LevelChunkSection ours, StringBuilder diff) {
        PalettedContainer.Data<BlockState> a = game.states.data;
        PalettedContainer.Data<BlockState> b = ours.states.data;
        Palette<BlockState> pa = a.palette();
        Palette<BlockState> pb = b.palette();
        boolean same = pa.getClass() == pb.getClass() && pa.getSize() == pb.getSize()
                && a.storage().getClass() == b.storage().getClass() && a.storage().getBits() == b.storage().getBits()
                && Arrays.equals(a.storage().getRaw(), b.storage().getRaw())
                && game.nonEmptyBlockCount == ours.nonEmptyBlockCount
                && game.tickingBlockCount == ours.tickingBlockCount
                && game.tickingFluidCount == ours.tickingFluidCount;
        for (int k = 0; same && k < pa.getSize(); k++) {
            same = pa.valueFor(k) == pb.valueFor(k);
        }
        if (!same) {
            diff.append(" section ").append(s).append(": game ").append(describe(game)).append(", ours ")
                    .append(describe(ours)).append(';');
        }
    }

    private static String describe(LevelChunkSection section) {
        PalettedContainer.Data<BlockState> data = section.states.data;
        StringBuilder sb = new StringBuilder();
        sb.append(data.palette().getClass().getSimpleName()).append('[');
        for (int k = 0; k < data.palette().getSize(); k++) {
            sb.append(k == 0 ? "" : ",").append(data.palette().valueFor(k));
        }
        return sb.append("] bits=").append(data.storage().getBits()).append(" counts=")
                .append(section.nonEmptyBlockCount).append('/').append(section.tickingBlockCount).append('/')
                .append(section.tickingFluidCount).toString();
    }

    private static void compareHeightmap(ChunkAccess chunk, Heightmap.Types type, long[] expected, StringBuilder diff) {
        long[] game = chunk.getOrCreateHeightmapUnprimed(type).getRawData();
        boolean same = expected == null ? allZero(game) : Arrays.equals(game, expected);
        if (!same) {
            diff.append(" heightmap ").append(type).append(" differs;");
        }
    }

    private static boolean allZero(long[] raw) {
        for (long word : raw) {
            if (word != 0L) {
                return false;
            }
        }
        return true;
    }

    /** Chunks filled here and chunks handed back to the game's loop, for the log. */
    public static String stats() {
        return "fast=" + FAST.get() + " fallback=" + FALLBACK.get();
    }
}
