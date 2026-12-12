package dev.superchunk.compat;

import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * Whether SuperChunk may read or write a {@link PalettedContainer}'s {@code data} (its palette and bit storage)
 * directly, as several fast paths do.
 *
 * <p>Only a plain {@code PalettedContainer} keeps its blocks there. A subclass can keep them elsewhere and override
 * the methods that read and write them: Bye Pregen's arena storage ({@code ArenaBlockStatePalettedContainer}, on
 * both loaders) does this for every section of a chunk that is still generating, and with its server-runtime
 * option for finished chunks too. Its {@code data} is a shared all-air placeholder. A fast path reading that
 * placeholder sees air everywhere. The block light engine found no light sources that way, so torches, lava and
 * glow lichen placed by worldgen gave no light (GitHub #49). A fast path writing to it fails: the placeholder
 * palette has no resize handler, so adding a block to it throws, and a write to its storage is lost.
 *
 * <p>For any other container, go through its methods ({@code get}, {@code getAll}, {@code maybeHas},
 * {@code LevelChunkSection.setBlockState}, ...), as vanilla does.
 */
public final class PlainContainers {

    private PlainContainers() {
    }

    /** True when {@code container}'s blocks are in its {@code data}: it is a {@code PalettedContainer} itself. */
    public static boolean plain(PalettedContainer<?> container) {
        return container.getClass() == PalettedContainer.class;
    }
}
