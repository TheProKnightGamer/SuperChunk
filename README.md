# SuperChunk

**Extremely fast chunk generation for Minecraft.** A server-side worldgen
performance mod for NeoForge 1.21.1. It merges C2ME, ScalableLux, Lithium,
Noisium, and VMP into a single jar, adds its own exact worldgen optimizations
(written up in `analysis/`), and offloads terrain generation to the GPU via OpenCL.
A Forge 1.20.1 port lives on the
[`forge-1.20.1`](https://github.com/TheProKnightGamer/SuperChunk/tree/forge-1.20.1) branch.

## 16× vanilla

Chunky pregen, radius 2048 (66,049 chunks), fresh worlds, RTX 3070 + i7-14700K, quiet box.
Four configurations, each at its own best settings, run **interleaved** over two rounds (three
for the GPU), with a SuperChunk 0.6.1 build of 2026-11-05:

| Configuration | chunks/sec | Wall time | vs vanilla | CPU per chunk |
|---|---|---|---|---|
| Vanilla NeoForge 1.21.1 | 116.3 | 9 m 28 s | 1.0× | 43.4 ms |
| The same upstream mods, separately | 600.5 | 1 m 50 s | 5.2× | 38.1 ms |
| SuperChunk, CPU only | 1,362.0 | 48 s | 11.7× | 18.5 ms |
| **SuperChunk + GPU offload** | **1,874.4** | **35 s** | **16.1×** | **13.6 ms** |

Reproducibility across the rounds: vanilla 115.9/116.7, upstream 595.0/606.0, CPU-only
1376.0/1347.9, GPU 1942.6/1738.1/1942.6. Measuring the steady state instead of the whole wall
(excluding Chunky's ramp-up and tail) gives 122 / 621 / 1,443 / **2,050** cps.

Every configuration got the same 16 GB heap, the same Generational ZGC, 22 C2ME workers where
applicable, and the same raised Chunky in-flight chunk limit — so this compares the mods, not who
remembered the flags. The upstream row is **C2ME 0.4.0-alpha.0.115 + Lithium 0.15.4 + ScalableLux
0.3.0-alpha.0.6 + Noisium 2.3.0**, each with its own default config; VMP is not in it because it
has no NeoForge build, and its SuperChunk port is player-watching work that does nothing in a
pregen with no players.

So: merging the upstream mods and tuning them is worth **2.3×** over running them separately, and
the GPU offload is worth a further **+38%** on top of that.

No faults, crashes, or OOMs in any run. Generation is checked against vanilla over
hundreds of millions of blocks. The default fp32 compact-ID mode can produce rare
block differences; see **Parity** below.

The same benchmark on 2026-08-08 gave 836 chunks/sec on the CPU and 1,258 with the GPU (11.0×).
The gain since then is exact work on both paths: cheaper ores, surfaces, lighting, noise fill and
chunk saves on the CPU, and on the GPU the corner hoist, the Beardifier in the decide kernel and
small-batch work-groups (each written up in `analysis/`).

**Other dimensions.** The numbers above are the overworld. The Nether and the End have no noise
aquifers, and until 2026-11-27 none of the noise fill's cell shortcuts applied there; the End also
recomputed its island test about 90,000 times per chunk. With those fixed and the Nether's surface
rules answered by height away from cave floors and ceilings, an End pregen takes about half the
time (64 s to 30 s for 66,049 chunks) and a Nether pregen about two thirds (91 s to 58 s), with
identical terrain. Datapack and mod dimensions built the same way (`aquifers_enabled: false`) get
the same shortcuts. The GPU adds nothing in these dimensions yet
(`analysis/nether-end-2026-11-26.md`).

**Loading saved chunks.** A player joining an area that is already on disk costs the server about
an eighth less CPU since 2026-11-28 (21.3 instead of 24.7 CPU seconds for 3,653 chunks). Three
changes do it:
- block counting without a hash map
- a chunk-save buffer that takes no lock
- lighting edge checks that skip the rows where the stored light already settles the answer

All three keep the same blocks, light and saved bytes (`analysis/cold-load-2026-11-28.md`).

**In testing: `player.clientLink`.** The server half of a faster chunk delivery for players who run a
companion client mod. That client mod is still being tested and is not released, and it is not
confirmed that it will be; these options may change or be removed. Without it nothing changes:
every player is sent chunks exactly as before.

## Install

1. Install NeoForge **1.21.1** (Java 21), client or dedicated server.
2. Drop **`superchunk-<version>.jar`** into `mods/`. That one jar works on both
   sides — it bundles the OpenCL bindings it needs and leaves a client's own
   LWJGL alone. The OpenCL driver comes from your GPU vendor's normal driver.
3. GPU offload is off by default. Turn it on with `gpu.enabled=true` in
   `config/superchunk.properties`; it needs an OpenCL GPU with double-precision
   (fp64) support, and falls back to the CPU path cleanly when none is usable.
4. Optional tuning — worker count and heap are the only machine-specific knobs.
   Worldgen threads are `c2me.globalExecutorParallelism` in
   `config/superchunk.properties` (C2ME sizes them automatically by default);
   heap is the usual JVM flag, e.g. `-Xmx16G`.

   **Pregenerating with Chunky?** You no longer need `-Dchunky.maxWorkingCount`.
   Chunky caps in-flight chunks with a semaphore whose size defaults to **50** —
   sized for vanilla's synchronous chunk pipeline, so it hard-caps throughput at
   `50 / per-chunk latency` no matter how fast generation is. SuperChunk now sets
   it from `pregen.chunkyWorkingCount` (default `auto` = 12 per CPU thread, at
   least 256, never more than 128 per GB of heap). An explicit `-D` still wins;
   `default` opts out. More is not better: each chunk in flight keeps about 30
   neighbours loaded and the garbage collector pays for them (1024 instead of
   256 cost 12–16% more CPU per chunk on an 8 GB heap, with or without the
   GPU). If the heap fills up anyway (heavy world generation mods),
   `pregen.memoryGate` slows Chunky down and logs a warning instead of letting
   the server stall.
5. SuperChunk is quiet by default: it logs only warnings and errors. Set
   `logging.verbose=true` in `config/superchunk.properties` to also see its
   startup summaries and any diagnostics you enable — do that before
   capturing a log for a bug report.

**Do not also install standalone C2ME, ScalableLux, Noisium, or VMP** — they're
inside this jar. Standalone **Lithium is fine**: if one is present, SuperChunk's
bundled copy stands down and the installed one takes over.

**Skein:** With the updated Skein cell bridge, SuperChunk supports parallel
dimensions, entities, random blocks, block entities, and opted-in scheduled ticks.
It automatically disables the conflicting shared Lithium caches before mixins
load, for either bundled or standalone Lithium. Skein checks Lithium's actual
startup configuration. Older Skein builds retain dimension-only support.
SuperChunk keeps ownership of serialization, so Skein's parallel-saving phase
stays off. Reloads preserve these rules. Command blocks and command minecarts
wait for cell and dimension barriers within the same server tick, preserving
selectors and conditional command chains. See [compatibility.txt](compatibility.txt)
for the tested versions and limitations.

## Compatibility

SuperChunk is boot-tested alongside the most-downloaded NeoForge 1.21.1 optimization mods, and
its mixins are checked against the 989 most-downloaded NeoForge 1.21.1 mods.
[compatibility.txt](compatibility.txt) lists what was tested, what was fixed, and the few known
incompatibilities. Where another mod changes the same vanilla code as one of SuperChunk's
optimizations, SuperChunk wraps that code instead of replacing it and steps aside while the other
mod's change is present, so both load. Most of the vanilla methods the bundled mods replace
outright, and most of the calls they redirect, are handed back the same way: when another mod
hooks one, that replacement is left out and the game's own code runs
(`analysis/overwrite-standdown-2026-11-26.md`).

Fixed since 0.6.1:
- world-creation crashes with Collections of Optimizations, Bye Pregen, and Villager Guard
  Gunners ([#35](https://github.com/TheProKnightGamer/SuperChunk/issues/35)). Bye Pregen's own
  lighting option (YA light) stays off, since SuperChunk already bundles a lighting engine;
- a server freeze with NTM: Decentralized
  ([#36](https://github.com/TheProKnightGamer/SuperChunk/issues/36));
- worlds of Better Cubic Chunks' cubic types could not be created
  ([#42](https://github.com/TheProKnightGamer/SuperChunk/issues/42)). While that mod is installed,
  SuperChunk's bundled lighting engine stands down and the game's own lights every world, because
  Better Cubic Chunks works inside the game's engine; chunks are lit again the first time they
  load after the mod is added or removed. GPU mode also stays off with it: it generates a few
  cubes at a time, which is slower on a GPU than on the CPU. Tested with Better Cubic Chunks 0.1.1.

Fixed since 0.7.0:
- no world could be created with Bye Pregen and Fabric API installed together, as in packs with
  Sinytra Connector ([#48](https://github.com/TheProKnightGamer/SuperChunk/issues/48)).
- with Bye Pregen, light sources placed by world generation (lava, torches, glow lichen) gave no
  light to the blocks around them until something next to them changed, and Distant Horizons'
  own LOD generation failed for some chunks and built wrong LODs for others
  ([#49](https://github.com/TheProKnightGamer/SuperChunk/issues/49));
- ModernFix and the Fabric API (as in packs with Sinytra Connector) no longer turn SuperChunk's
  noise and surface shortcuts off. With either installed, terrain noise took over twice the CPU
  time it does now;
- the same for YUNG's API (used by all of YUNG's structure mods) and Iron's Spells 'n Spellbooks: the
  noise shortcuts now step aside only in the chunks these mods change, near their own structures;
- no more false "please report this line" warnings about `ChunkMap` with Sable (Create Aeronautics).

Not compatible: **Better Chunk Loading** and **Moonrise**, which replace the same chunk system
SuperChunk does. The game stops at startup and names the mod to remove.

## What's inside

- **C2ME** — multithreaded chunk generation, IO, and loading
- **ScalableLux** — Starlight lighting engine, parallel light updates; new chunks light about 20%
  faster here, skipping work whose result is already known (`analysis/lighting-2026-10-23.md`)
- **Lithium** — general game-logic optimizations
- **Noisium** — worldgen noise, biomes, direct palette placement
- **VMP** — the area-based lookup of which players track a chunk (what is tracked and sent is the game's own)
- **FlowSched** — the async scheduler C2ME and ScalableLux build on
- **`dev.superchunk.gpu`** — original OpenCL worldgen offload
- **`dev.superchunk.worldgen`** — CPU worldgen shortcuts that keep vanilla's output; ore placement
  is about a third cheaper and surface building takes less than half its old time, with the same
  blocks (`analysis/ores-2026-10-24.md`, `analysis/surface-2026-10-24.md`)
- **`dev.superchunk.chunkio`** — chunk saves and loads read and write section palettes directly
  instead of through DataFixerUpper, with the same bytes (`analysis/chunk-save-encode-2026-10-30.md`)

## How the GPU path works

Worker threads hand chunks off at the noise-status seam and are immediately
freed. A drainer thread batches those requests and dispatches fused multi-chunk
kernels — all ~104 density functions are compiled to OpenCL by a custom AST
emitter — then a completer thread slices the results per chunk. A decide kernel
chained after them picks every block of the batch (terrain, aquifer water and
lava, ore veins) and reads back one byte per block, which the chunk is written
from directly ("compact IDs", on by default with the GPU). The corner kernel
computes the terrain's 2D shape (continentalness, erosion, ridges and the
offset/factor/jaggedness splines) once per corner column in a small pre-pass
instead of at every corner, and `sloped_cheese` once per corner. That cut the
corner kernel, most of the GPU's time, by 83–89%, with the same output bit for
bit (`analysis/gpu-corner-hoist-2026-10-21.md`). The decide kernel also adds
the terrain adaptation around structures (the Beardifier) from lookup tables the
CPU fills with its own functions, so chunks with villages and other structures no
longer fall back to the CPU's per-block loop (`analysis/gpu-beard-2026-10-22.md`).
Kernels launch one warp per work-group, so the small batches a server usually
sends spread over the whole GPU instead of a few of its cores
(`analysis/gpu-small-batches-2026-10-22.md`).
Compiled program
binaries are cached to disk, so the one-time JIT only recurs when your driver
changes (warm boot is ~11–13 s; a cold cache takes several minutes). On NVIDIA,
where most of a build is ptxas, SuperChunk compiles at ptxas level 1
(`-cl-nv-opt-level=1`): a cold boot on an RTX 3070 takes ~5 min instead of
~7.5, with the same output and throughput (`-Dsuperchunk.gpu.nvOptLevel`). What
shipped, the measurements, and what is next: [`GPU-AHEAD-PLAN.md`](GPU-AHEAD-PLAN.md).

Main files live in `src/main/java/dev/superchunk/gpu/dfc/`.

## Distant Horizons

DH's distant generation is wired into the same GPU batcher the server uses. In
DH's `INTERNAL_SERVER` mode its chunk requests already ran through SuperChunk's
chunk system, and SuperChunk now also registers itself as DH's C2ME accessor so
DH stops reporting "C2ME missing, slow world gen expected". In DH's own batch
generator (`SURFACE`/`FEATURES`, the dedicated-server default) each generation
group is prefetched through the cross-chunk batcher, which also gets those
chunks the GPU-computed block ids they previously could not reach.

SuperChunk also speeds up DH's own code:
- its world-gen region's lock on every block read;
- its id-map rebuild for each merged chunk;
- building a chunk's LOD and heightmaps, which read every block, biome and light value one by one
  (now once per palette id, biome cell and data point);
- the occlusion culler's opacity lookups;
- its byte-at-a-time reads of stored sections;
- its rough surface generator, which makes every LOD below full detail in play: it found each
  column's surface with about 30 evaluations of the terrain's density, and now computes the
  height-independent part of the terrain (continentalness, erosion, ridges, the terrain splines)
  once per column, about 85% less time per column with the same surface.

The climate lookups DH makes for chunks that have no biomes yet reuse their per-column values,
depth included. Each patch of DH's code applies only to the DH code it was checked against (DH
3.3.3, matched by a hash of the methods it relies on), so a DH update turns a patch off instead of
breaking DH.

Measured on DH 3.3.3 (`/dh pregen`, 36,864 chunks, DH's default 14 threads, RTX 3070,
2026-10-30, busy box):

| DH configuration | chunks/sec | CPU per chunk |
|---|---|---|
| DH alone, no SuperChunk | 292 | 46.4 ms |
| + SuperChunk, CPU only | 717 | 21.5 ms |
| + SuperChunk, GPU | 925 | 16.6 ms |

`/dh pregen` makes full-detail LODs only. In play, DH makes most of the view from its rough surface
generator: per column searched, 383-455 µs of DH's density evaluations became 59-64 µs (DH's own
search on 32,768 overworld columns, the same surface height in every one). Before the DH patches
the pregen runs above were 599 (CPU) and 697 (GPU) chunks/sec. The LODs are
identical to what DH builds alone (compared section by section in DH's repeatable terrain-only
mode, and chunk by chunk against DH's own LOD builder in a verify mode). That comparison also found two places where SuperChunk's terrain differed from vanilla,
both fixed: aquifer water at cave edges (all worlds) and a stale biome memo in DH's region.

Kill switches: `-Dsuperchunk.compat.distantHorizons=false` (all of it),
`-Dsuperchunk.dh.fastPaths=false` (only the patches of DH's code). Details and counters in
`compatibility.txt`.

## Parity

The corner and interpolation math runs in fp64 and is bit-exact to vanilla, with
every density function gated at registration. The compact-ids decide chain (on
by default) lets the GPU pick block identity; it was shipped only after a flip
census showed zero divergence across 455.9M blocks. Strict mode is one flag
away: `-Dsuperchunk.gpu.compactIds=off`.

An additional seed tested on 2026-09-21 found one stone/air difference in
143,200,256 compared blocks with fp32 decisions, reproduced at the same coordinate
in both the original and optimized jars. The original zero-flip census therefore
does not establish universal equivalence: a later census of 3.2 billion blocks found 20
differences, about one block in 160 million. See
[`analysis/optimization-2026-09-21.md`](analysis/optimization-2026-09-21.md)
for the optimization results and precision checks.

The CPU noise fill has a whole-pregen check besides the lockstep verify flags: with
`-Dsuperchunk.debug.noiseFillHash=<file>` every chunk's fill is hashed, and since a chunk's fill
depends only on its position and seed, two runs must agree chunk for chunk
(`tools/noisehashdiff.py`). Its first run found that SuperChunk's older cross-chunk aquifer
cache let the first chunk to compute an aquifer cell decide it for its neighbours where vanilla
computes it per chunk (5–7 chunks per 4,882 differed); fixed 2026-09-25, see
[`analysis/worldgen-big-2026-09-25.md`](analysis/worldgen-big-2026-09-25.md).
`-Dsuperchunk.debug.surfaceHash=<file>` does the same after the surface pass.

One deliberate difference from vanilla: when a datapack or mod feature reads a chunk
farther away than world generation allows, vanilla fails the whole chunk (and the
chunks around it can then never load); SuperChunk skips that feature in that chunk
and logs it once. Chunks vanilla can generate are unaffected.
`-Dsuperchunk.worldgen.skipOutOfRegionFeatures=false` restores vanilla's behaviour.
See `compatibility.txt` (DATAPACKS).

## Building

```bash
./gradlew build          # shippable jar: build/libs/superchunk-<version>.jar
./gradlew deployBundle   # copies it to build/deploy/
```

Install the plain jar, not the `-core` one — that rides inside it.

## Docs

- `GPU-AHEAD-PLAN.md` — the GPU path: what shipped, measurements, parity envelope, next steps
- `compatibility.txt` — tested mods and datapacks, fixes, and incompatibilities
- `MERGE_NOTES.md` — how the five upstream mods were merged
- `analysis/` — per-engine merge analyses
- `analysis/optimization-2026-09-21.md` — CPU/GPU consumer optimizations, regression checks, and fresh-world benchmarks
- `analysis/optimization-round2-2026-09-21.md` — further biome, aquifer, surface, serialization, and GPU allocation improvements
- `analysis/publication-review-2026-09-22.md` — independent review, Skein compatibility, and publication checks
- `analysis/optimization-2026-09-24.md` — exact biome-lookup (climate R-tree, zoom jitter) and allocation optimizations, with live parity and compatibility checks
- `analysis/review-2026-09-25.md` — code and performance review: chunk-save, hang and compatibility fixes, quiet logging, remaining backlog
- `analysis/jjthunder-freeze-2026-09-25.md` — diagnosis of a world freeze with the JJThunder To The Max datapack, and the 2026-09-26 follow-up (features reading too far are skipped instead of failing the chunk)
- `analysis/worldgen-big-2026-09-25.md` — noise-fill CPU pass (lerp tables, bulk multiply, air-cell skip), the pregen hash check, and the aquifer cell cache exactness fix
- `analysis/cpu-per-chunk-2026-10-11.md` — CPU cost per chunk: cell sign skip, shared corner columns and surface levels, region center chunk, lean surface writes, allocation; the surface hash check
- `analysis/chunk-save-encode-2026-10-30.md` — chunk saves encode each section's block and biome palettes without DataFixerUpper's codecs: the same bytes, about 40% less time per container
- `dist/README.md` — end-user install notes

## License

LGPL-3.0-only for the combined work (see `LICENSE`); MIT components retain their
notices in `NOTICE`. Credits: C2ME, FlowSched, and VMP (ishland), Lithium
(CaffeineMC), ScalableLux (RelativityMC), Noisium (Steveplays28).
