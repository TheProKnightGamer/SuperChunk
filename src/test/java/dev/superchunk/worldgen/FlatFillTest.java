package dev.superchunk.worldgen;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import net.minecraft.core.IdMapper;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * The storage half of the superflat layer fill ({@link FlatFill}) against the game's own writes, without booting
 * the game: the word fill against {@code SimpleBitStorage.set} at every width, and a section filled a layer at a
 * time against the same layers written block by block in the game's order (palette type, size and order,
 * storage width and words). Counters, heightmaps and the real block registry are checked in the server
 * ({@code -Dsuperchunk.worldgen.flatFill.verify=true}).
 */
public final class FlatFillTest {

    public static void main(String[] args) {
        Random random = new Random(0xf1a7L);
        int ranges = fillRanges(random);
        int sections = layeredSections(random);
        System.out.println("FlatFillTest: " + ranges + " ranges and " + sections + " sections identical");
    }

    private static int fillRanges(Random random) {
        int cases = 0;
        for (int bits = 1; bits <= 31; bits++) { // ids are ints
            for (int trial = 0; trial < 400; trial++) {
                int size = trial % 3 == 0 ? 4096 : 1 + random.nextInt(5000);
                SimpleBitStorage game = new SimpleBitStorage(bits, size);
                long[] raw = game.getRaw();
                for (int w = 0; w < raw.length; w++) {
                    raw[w] = random.nextLong(); // padding bits included: neither version may touch them
                }
                SimpleBitStorage ours = new SimpleBitStorage(bits, size, raw.clone());
                int from = random.nextInt(size);
                int to = trial % 5 == 0 ? size : from + random.nextInt(size - from + 1);
                int id = (int) (random.nextLong() & ((1L << bits) - 1L));
                for (int i = from; i < to; i++) {
                    game.set(i, id);
                }
                FlatFill.fillRange(ours, from, to, id);
                check(Arrays.equals(game.getRaw(), ours.getRaw()),
                        "fillRange bits=" + bits + " size=" + size + " [" + from + ", " + to + ") id=" + id);
                cases++;
            }
        }
        return cases;
    }

    private static int layeredSections(Random random) {
        IdMapper<Object> registry = new IdMapper<>();
        List<Object> values = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            Object value = new Object();
            values.add(value);
            registry.add(value);
        }
        Object air = values.get(0);
        int cases = 0;
        for (int pool : new int[] {1, 2, 3, 4, 8, 15, 16, 17, 40, 300, 1000}) {
            for (int trial = 0; trial < 2000; trial++) {
                Object[] layers = new Object[16];
                int filled = trial % 7 == 0 ? random.nextInt(17) : 16; // a top section the layers end inside
                for (int dy = 0; dy < filled; dy++) {
                    int pick = random.nextInt(10);
                    layers[dy] = pick == 0 ? null : pick == 1 ? air : values.get(1 + random.nextInt(pool));
                }
                PalettedContainer<Object> game =
                        new PalettedContainer<>(registry, air, PalettedContainer.Strategy.SECTION_STATES);
                PalettedContainer<Object> ours =
                        new PalettedContainer<>(registry, air, PalettedContainer.Strategy.SECTION_STATES);
                boolean onlyAir = true;
                for (int dy = 0; dy < 16; dy++) {
                    Object value = layers[dy];
                    if (value == null || value == air && onlyAir) {
                        continue; // FlatLevelSource skips null; ProtoChunk returns at once for air into an all-air section
                    }
                    onlyAir &= value == air;
                    for (int x = 0; x < 16; x++) {
                        for (int z = 0; z < 16; z++) {
                            game.getAndSet(x, dy, z, value);
                        }
                    }
                }
                for (int dy = 0; dy < 16; dy++) {
                    Object value = layers[dy];
                    if (value == null || value == air) {
                        continue;
                    }
                    ours.getAndSet(0, dy, 0, value);
                    FlatFill.fillRestOfLayer(ours, dy);
                }
                compare(game, ours, "pool=" + pool + " trial=" + trial + " layers=" + Arrays.toString(ids(registry, layers)));
                cases++;
            }
        }
        return cases;
    }

    private static void compare(PalettedContainer<Object> game, PalettedContainer<Object> ours, String what) {
        Palette<Object> pa = game.data.palette();
        Palette<Object> pb = ours.data.palette();
        check(pa.getClass() == pb.getClass(), what + ": palette " + pa.getClass() + " vs " + pb.getClass());
        check(pa.getSize() == pb.getSize(), what + ": palette size " + pa.getSize() + " vs " + pb.getSize());
        for (int k = 0; k < pa.getSize(); k++) {
            check(pa.valueFor(k) == pb.valueFor(k), what + ": palette entry " + k);
        }
        check(game.data.storage().getClass() == ours.data.storage().getClass(), what + ": storage class");
        check(game.data.storage().getBits() == ours.data.storage().getBits(), what + ": storage bits");
        check(Arrays.equals(game.data.storage().getRaw(), ours.data.storage().getRaw()), what + ": storage words");
    }

    private static int[] ids(IdMapper<Object> registry, Object[] layers) {
        int[] ids = new int[layers.length];
        for (int i = 0; i < layers.length; i++) {
            ids[i] = layers[i] == null ? -1 : registry.getId(layers[i]);
        }
        return ids;
    }

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }
}
