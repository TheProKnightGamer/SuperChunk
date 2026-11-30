# The Nether, the End and other dimensions without noise aquifers — 2026-11-26/27

The request was to bring the GPU to the Nether and the End, where it did nothing: with the 0.6.1
jar a Nether pregen took 91 s and an End pregen 42 s for 66,049 chunks with the GPU on or off
(r2048, 5 GB heap, 7 workers, a busy box). A JFR profile of each said why, and the answer was not
on the GPU.

## Where the time was

Shares of worldgen thread time, GPU off:

| | Nether | End |
|---|---|---|
| Noise fill | 19% | 71% |
| Surface | 25% | 2% |
| Features | 14% | 1% |
| Scheduler | 9% | 12% |
| Lighting | 8% | — |

- **End.** Two thirds of the noise fill, 47% of all worldgen thread time, was one loop:
  `EndIslandDensityFunction.getHeightValue` asks, for each of the 625 chunk coordinates around a
  point, whether an island is centred there (`islandNoise.getValue(cx, cz) < -0.9`). The answer
  depends on the chunk coordinate and the seed only, and it was recomputed on every call: about 145
  calls per chunk, 90,000 simplex evaluations.
- **Both.** `[cell-sign] not used for a fill: aquifer net.minecraft.world.level.levelgen.Aquifer$1`.
  Every cell-level shortcut of the noise fill (cells proven all air or all solid from their corner
  values, written or skipped whole) was tied to the overworld's noise aquifer. These dimensions use
  `Aquifer.createDisabled`, so they ran the per-block loop for every block of open sky and solid rock.
- **Nether.** The surface pass ran the whole rule tree for every netherrack block, and wrote
  netherrack over netherrack: the tree's last rule answers netherrack for whatever nothing else claimed.

## What changed

**The End's islands are remembered** (`worldgen/EndIslandCache`, `MixinEndIslandCache`). The noise
is evaluated once per chunk coordinate, a 32 x 32 page at a time, and each page keeps only the
coordinates that pass the test. `getHeightValue` is answered by walking the islands of the (at most
four) pages its 25 x 25 window touches, with the game's own float expressions in the game's operand
order; a maximum of finite floats does not depend on the order it is taken in. The game's method
stays in place under a `@WrapMethod` and runs when another mod hooks it or `SimplexNoise.getValue`.

**The cell shortcuts work without a noise aquifer** (`MixinDisabledAquiferAir`,
`worldgen/ColumnFluidPicker`, `MixinFluidPickerColumn`, the bind condition in
`MixinNoiseChunkCellSign`). The disabled aquifer answers a solid value with null and a non-solid one
with `picker.computeFluid(x, y, z).at(y)`. Vanilla's picker reads the height only, so a cell is air
exactly when each of its heights is. The picker is wrapped (every call still goes to the game's)
only while nothing else hooks `createFluidPicker`; with any other picker, or another mod's mixin in
the aquifer class, the per-block fill runs as before.

**The surface rules are answered by height away from floors and ceilings**
(`DeepSurfaceRules.interior`, the loop in `MixinSurfaceSystemFast`). The Nether's tree has no
preliminary surface; its rules are gated by stone-depth checks (`ON_FLOOR`, `UNDER_FLOOR`,
`UNDER_CEILING`), each false for a block with more solid blocks above (or below) it in its run than
`1 + offset`, plus the column's surface depth where the check adds it. For exactly those blocks a
second table holds what the tree returns with every stone-depth check false: what the checks gate
gives nothing, and the tree decides by height (the Nether: bedrock gradients at floor and roof,
netherrack between). `yBlockCheck` conditions with nothing added on either side are now evaluated
by height in both tables. Three smaller things in the same loop: a rule's answer equal to the block
already there is not written (writing a block over itself changes no palette entry, counter or
heightmap; a state with a fluid is still written, for its post-processing mark); the capped stone
depth below a block is stepped from the block above instead of scanned again; and the table is only
built for a tree made of vanilla's rule classes with no stone-depth check that reads the secondary
surface noise, so the overworld's tree does not get one.

None of this is specific to the two vanilla dimensions. Any dimension with
`aquifers_enabled: false` gets the cell shortcuts, and any rule tree of that shape the surface
table, which is how most datapack and mod dimensions are built.

Switches: `-Dsuperchunk.worldgen.endIslandCache=false`,
`-Dsuperchunk.worldgen.disabledAquiferCells=false`,
`-Dsuperchunk.worldgen.interiorSurfaceRules=false`. `endIslandCache.verify`, `cellSignSkip.verify`,
`airCells.verify` and `deepSurfaceRules.verify` compute every answer the slow way too and count
differences.

## Results

Same seed, fresh world per leg, the jar before these changes against the jar after them.

| | Before | After | |
|---|---|---|---|
| End, r2048 (66,049 chunks), NeoForge, 4 GB heap | 64 s | 30 s | 2.1x |
| End, r2048, Forge 1.20.1 | 76 s | 45 s | 1.7x |
| End, CPU per chunk, NeoForge, 5 GB heap | 5.85 ms | 2.83 ms | -52% |
| Nether, r2048, NeoForge, 5 GB heap | 91 s | 58 s | 1.57x |
| Nether, CPU per chunk, same legs | 11.66 ms | 8.03 ms | -31% |
| Nether, r1024 (16,641 chunks), Forge 1.20.1, 4 GB heap | 34 s | 27 s | 1.26x |

Identical terrain: per-chunk noise-fill and surface hashes, 0 chunks differing in every pair. End
r2048 68,121 chunks, Nether r1024 17,689, overworld r512 4,761, on both loaders.

Self-checks (each answer also computed the slow way):

| | NeoForge 1.21.1 | Forge 1.20.1 |
|---|---|---|
| End: island heights | 9.61 M, 0 mismatches | 9.59 M, 0 |
| End: cells decided whole | 92.8% of 8.83 M; 2.09 B blocks, 0 mismatches | 92.7% of 9.31 M; 2.14 B, 0 |
| Nether: cells decided whole | 66.7% of 2.76 M; 236 M blocks, 0 | 70.1% of 3.24 M; 290 M, 0 |
| Nether: surface answers by height | 167.5 M blocks, 0 | 167.5 M, 0 |

After the changes the End's time is the scheduler (40%), noise (17%, the cell corners' blended
noise) and bookkeeping; the Nether's is surface (20%), features (18%), noise (13%), scheduler (12%)
and lighting (11%).

## Datapack and mod dimensions

Three dimensions without noise aquifers from a test datapack: vanilla's unused `caves` and
`floating_islands` noise settings, and the overworld's with `aquifers_enabled: false`. r1024 =
16,641 chunks each, NeoForge, the cell shortcuts alone (before the surface table):

| Dimension | Before | After | Cells decided whole | Self-check |
|---|---|---|---|---|
| `caves` (stone, water up to y 32, lava below -54) | 43 s | 39 s | 55% | 283 M blocks, 0 mismatches |
| `floating_islands` | 39 s | 33 s | 77% | 541 M, 0 |
| overworld terrain without aquifers, ore veins on | 49 s | 35 s | 89% | 915 M, 0 |

Per-chunk hashes identical in all three, on both loaders, before and after the surface change too.

## The GPU

With the changes above, GPU mode neither helps nor hurts in these two dimensions. Two interleaved
rounds each, 4 GB heap: Nether r2048, 111 and 101 s with the GPU off, 107 and 96 s with it on; End
r4096, 105 and 108 s off, 106 and 108 s on. Today the GPU computes each chunk's corner grid there,
one unbatched dispatch per chunk, and the CPU does the rest.

A full GPU path was not built. It needs two things: a batcher per dimension (the batcher is built
for one function group, the overworld's; the Nether's single interpolated function is not a group
at all), and a block-decision plan for dimensions without a noise aquifer (the aquifer step
replaced by the picker's per-height table; the one-byte id alphabet already covers the default
block, air, water and lava). What it could gain is bounded by what the noise fill still costs:
13% of worldgen thread time in the Nether and 17% in the End, part of which is corner noise the
GPU already computes.
