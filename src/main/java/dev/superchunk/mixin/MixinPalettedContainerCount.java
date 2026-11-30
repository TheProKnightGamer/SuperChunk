package dev.superchunk.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.superchunk.chunkio.PaletteCounting;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import net.minecraft.util.BitStorage;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.world.level.chunk.Palette;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * SuperChunk: {@code PalettedContainer.count} without a hash-map update per block.
 *
 * <p>Every section read from disk counts its blocks once ({@code LevelChunkSection}'s constructor calls
 * {@code recalcBlockCounts}, which calls this). Vanilla does it with {@code Int2IntOpenHashMap.addTo(id, 1)} for
 * each of the 4,096 entries. In a profile of a player joining an area that is already on disk, that was 16% of
 * the time the loading threads spent.
 *
 * <p>Here the entries are counted into an array indexed by palette id, and the map is filled afterwards with one
 * insert per distinct id, in the order the ids first appear. That is the order vanilla inserts them in, so the
 * map has the same layout and the callbacks come in the same order with the same arguments. Storage wider than
 * ten bits (the global palette) and anything that is not plain {@code SimpleBitStorage} goes to vanilla.
 *
 * <p>The bundled Lithium already counts here with an array ({@code chunk.serialization.PalettedContainerMixin},
 * a HEAD inject), and it reports every palette entry in id order, entries with a count of 0 included. This wrap
 * sits outside that inject, so on the fast path neither runs: the callbacks come as vanilla makes them, no zero
 * counts. What {@code recalcBlockCounts} and Lithium's flag counters add up is the same either way. On the
 * paths that fall through, the original runs with Lithium's inject in it.
 * Disable with {@code -Dsuperchunk.chunkio.paletteCount=false}.
 */
@Mixin(PalettedContainer.class)
public abstract class MixinPalettedContainerCount<T> {

    @Unique
    private static final boolean SUPERCHUNK$COUNT_ENABLED =
            Boolean.parseBoolean(System.getProperty("superchunk.chunkio.paletteCount", "true"));

    /** Stand down when another mod hooks the replaced method ({@link dev.superchunk.worldgen.ForeignHooks}). */
    @Unique
    private static byte superchunk$countHooks;

    @Unique
    private static boolean superchunk$countUnhooked() {
        byte state = superchunk$countHooks;
        if (state == dev.superchunk.worldgen.ForeignHooks.UNKNOWN) {
            state = dev.superchunk.worldgen.ForeignHooks.state("The palette count replica (PalettedContainer.count)",
                    "net.minecraft.world.level.chunk.PalettedContainer#count");
            superchunk$countHooks = state;
        }
        return state == dev.superchunk.worldgen.ForeignHooks.CLEAR;
    }

    @Shadow
    public volatile PalettedContainer.Data<T> data;

    // @WrapMethod, as for getAll: it composes with another mod's wrap of count on the paths that fall through.
    @WrapMethod(method = "count", require = 0)
    private void superchunk$fastCount(PalettedContainer.CountConsumer<T> consumer, Operation<Void> original) {
        if (!SUPERCHUNK$COUNT_ENABLED || !superchunk$countUnhooked()) {
            original.call(consumer);
            return;
        }
        final PalettedContainer.Data<T> d = this.data;
        final Palette<T> palette = d.palette();
        final BitStorage storage = d.storage();
        final int bits;
        if (palette.getSize() == 1 || storage.getClass() != SimpleBitStorage.class
                || (bits = storage.getBits()) > PaletteCounting.MAX_BITS) {
            original.call(consumer);
            return;
        }
        // Same inserts in the same order as vanilla's addTo(id, 1) at each id's first entry: same table, same walk.
        final Int2IntOpenHashMap map = PaletteCounting.count(storage.getRaw(), bits, storage.getSize());
        map.int2IntEntrySet().forEach(entry -> consumer.accept(palette.valueFor(entry.getIntKey()), entry.getIntValue()));
    }
}
