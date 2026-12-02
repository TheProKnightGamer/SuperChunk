# Superflat worlds: the layer fill — 2026-12-02

The question was whether custom superflat worlds could be made faster. A JFR profile of a Chunky pregen
with the 0.7.0 jar (CPU mode, r4096, 5 GB heap, which limits C2ME to 7 workers) gave two different answers
for two presets:

| | Classic flat (4 layers) | Tunnelers' Dream (237 layers) |
|---|---|---|
| Rate | about 4,700 cps | about 1,000 cps |
| Layer fill (`FlatLevelSource.fillFromNoise`) | 4.5% | 48.5% |
| of which `Heightmap.update` | | 25% |
| Scheduler | 45% | |
| Features | | 21% |

Classic flat is bound by the chunk system and lighting, with nothing flat-specific worth changing. A tall
preset spends half its worldgen time in the fill loop: 237 layers × 256 blocks, each written through
`ProtoChunk.setBlockState` and each updating `OCEAN_FLOOR_WG` and `WORLD_SURFACE_WG` twice (once in
`setBlockState`, once in the fill loop itself).

## What changed

`worldgen/FlatFill` + `mixin/MixinFlatLevelSourceFill` (a `@WrapMethod` on `fillFromNoise`).

- **The column is worked out once.** Every chunk of a flat world gets the same layers, so the layer states,
  the per-layer counter increments and the final heightmap data are computed once per generator and world
  height (`FlatFill.Column`, rebuilt only if the layer list or the height changes).
- **A layer at a time.** For each layer the block at x = 0, z = 0 is written with the section's own
  `setBlockState`, so palette growth, resizes and every hook on that method happen exactly as the game does
  them. The other 255 entries of the layer get that block's palette id in the bit storage directly (whole
  words where the layer covers them). The section's three counters and the bundled Lithium's flag counters
  get the same increments the game's 255 writes would make.
- **Heightmaps once.** Both worldgen heightmaps end at one above the highest layer that passes their test, in
  every column, so they are set from the precomputed data.
- **Steps aside** to the game's loop when another mod hooks `fillFromNoise`, `ProtoChunk.setBlockState`,
  `LevelChunkSection.setBlockState`, `PalettedContainer.getAndSet`/`getAndSetUnchecked` or
  `Heightmap.update`, and for any chunk that is not a plain `ProtoChunk` with all-air sections, the
  game's block-state palette strategy, empty worldgen heightmaps and a status that keeps exactly those
  two heightmaps. The first chunk handed back is logged with the reason.

### Why the result is identical

- A layer is one state at one y: storage entries `y * 256 .. y * 256 + 255`. Only the first write of a layer
  can add a value to the palette, so only it can resize the container. When it does, the layers below are
  complete in both versions, and the resize copies the same storage into the same palette order. The other
  255 writes find the value in the palette and change only their own entry.
- Plain air layers are skipped. In an all-air section the game skips them too (`ProtoChunk.setBlockState`
  returns at once). In any other section air is already in the palette and the whole layer is still air,
  so the game's write changes nothing.
- Counters are added, not recounted. `recalcBlockCounts` counts fluids differently from the incremental
  arithmetic in `setBlockState` (it adds every fluid to the non-empty count and only randomly ticking fluids
  to the ticking-fluid count), so a recount would differ from the game for water and lava layers.
- The heightmaps start at zero and get bottom-up updates, one block per y, so `Heightmap.update`'s scan-down
  branch (a non-matching block exactly at the current top) never runs.
- An earlier plan wrote uniform sections as a single-value palette. That would not be identical: the game's
  palette for a section is built by appending states in write order and resizing, and the saved palette
  order, the storage width and Lithium's counters all follow from that.

## Checks

- **`flatFillRegressionTest`** (`FlatFillTest`, standalone): the word fill against `SimpleBitStorage.set`
  at every width 1–31, padding bits included (12,400 ranges), and 22,000 random 16-layer sections (null
  and air layers, partial top sections, pools of 1 to 1,000 states, so linear, hash-map and global
  palettes) filled a layer at a time against the game's block-by-block order. Palette type, size and
  order, storage width and words: all identical. A top-down fill (negative control) fails it at once.
- **In-server self-check** (`-Dsuperchunk.worldgen.flatFill.verify=true`): the game's loop runs on the
  chunk, then copies of its sections are filled this way and compared, along with the three counters and
  both heightmaps, chunk by chunk. Presets were:
  - classic and Tunnelers' Dream (with decoration)
  - air gaps with water, lava, kelp, cave air, leaves, ice, sand, seagrass, void air and structure void
  - air-like layers only at the bottom of a section
  - a layer list ending mid-section
  - 501 layers in a 384-high world
  - the void preset
  - 33 distinct blocks (hash-map palette)

  Results, 0.7.0 + this change, fresh world per run: 8 presets, 46,216 pregen chunks (plus each world's
  spawn chunks), then 5 more runs (21,125 chunks), then 18 short fresh starts of the air-gap preset. The
  only disagreements were in the first moments of air-gap worlds. In 7 of 22 fresh air-gap starts, 1 to 4
  chunks within two chunks of spawn differed, and every time it was the game's own fill that lacked the
  cave-air, void-air and structure-void layers. The cause is in vanilla (next section). The self-check
  now skips a chunk when the layer list changed during the game's fill, and logs the first one. With
  that: 10 more fresh air-gap starts plus air gaps, air-like layers and Tunnelers' Dream at 4,225 chunks
  each, 15,565 chunks, 0 mismatches. 3 of the 10 starts skipped a chunk.
- **Saved worlds, fast against `-Dsuperchunk.worldgen.flatFill=false`** (no decoration, no structures, so
  the fill is all of generation; `tools/worlddiff.py --spawn-exclusion 0`): Tunnelers' Dream, air gaps and
  the 33-block preset, 1,089 full chunks each: identical blocks, biomes, heightmaps, ticks and
  post-processing lists.

## Speed

Process CPU from Chunky start to finish divided by chunks, r2048 (66,049 chunks), 5 GB heap, 7 workers,
GPU off, alternating legs:

| | Off | Fast |
|---|---|---|
| Tunnelers' Dream, leg 1 | 8.97 ms/chunk, 969 cps | 6.70 ms/chunk, 1,497 cps |
| Tunnelers' Dream, leg 2 | 9.02 ms/chunk, 969 cps | 6.52 ms/chunk, 1,568 cps |
| Classic flat | 2.80 ms/chunk, 4,117 cps | 2.81 ms/chunk, 4,118 cps |

Tall presets: about 26% less CPU per chunk and about 1.6x the rate. Classic flat: no change, as the
profile predicted.

Forge 1.20.1 (the same change; `forge-1.20.1/PORT-NOTES.md`), same setup: Tunnelers' Dream 8.92 and 8.54 ms
per chunk off against 6.63 and 6.49 fast (998 and 1,063 cps against 1,569 and 1,647); classic 2.98 against
3.00 ms.

## Switches

- `-Dsuperchunk.worldgen.flatFill=false`: the game's loop.
- `-Dsuperchunk.worldgen.flatFill.verify=true`: the self-check above (slower than either path).

## The layer list changes once per world start (vanilla)

`FlatLevelGeneratorSettings.adjustGenerationSettings` runs the first time the world needs the biome's
features. It walks the generator's own layer list and sets every layer that fails `MOTION_BLOCKING` to null:
air, cave air, void air and structure void, and in other presets plants, rails, carpets and so on. Fluids
and waterlogged blocks pass, so they stay. It then adds one `FILL_LAYER` feature per nulled layer at
`TOP_LAYER_MODIFICATION`, the last decoration step, which places the layer's block wherever that y is
still air. 1.20.1 has the same code. Two consequences:

- After the first moments of a world, those layers are not part of the fill at all. The column is checked
  against the list on every fill, so it is rebuilt once from the list with nulls (the log shows the
  "superflat layer fill" line a second time).
- While that walk runs, fills on other workers read a list that is changing under them. The game's loop
  reads it live and may skip some of those layers. Our fill uses the column as it stood when the fill
  began. Either way the fill-layer feature puts the missing layers in at decoration, so the chunk ends the
  same. That is why the saved worlds never differed.

Found with a diagnostic build that copied the list before and after the game's loop. In a failing run, the
same list object had null at indices 11–15, 19–38, 45–50 and 57–118 after the loop, and it held the full
layers before it.
