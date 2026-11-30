# Replaced methods and redirected calls give way to other mods' hooks — 2026-11-26

SuperChunk carries C2ME's, Lithium's, VMP's and Starlight's `@Overwrite`s: 77 registered mixins
replace at least one method of their target outright. Mixin refuses an injector whose target method
was replaced by a mixin of the same or a higher priority ("cannot inject into X merged by Y with
priority N"). It refuses before it looks for the injection point, so `require = 0` does not help
the other mod, and the game does not start. Collections of Optimizations and Valkyrien Skies were
both this. Only injectors at a method's entry or exits (`HEAD`, `RETURN`, `TAIL`) are exempt.

Most of those replacements are plain speed-ups: without the mixin the game's own method runs and
the result is the same. So they now step aside when another mod hooks the same method.

## How it works

`SuperChunkMixinExtension.preApply` already sees the set of mixins Mixin is about to apply to a
class (it removes Bye Pregen's YA light there). `OverwriteStandDown.run` now reads that set:

1. For each SuperChunk mixin in it, the methods it replaces: its `@Overwrite`s, and methods without
   a Mixin annotation that the target also declares (Mixin replaces those too).
2. For every other mod's mixin in it, each injector's `method` selectors, resolved through that
   mixin's own reference map (Forge 1.20.1 runs on SRG names), and its `@At`s.
3. A clash is an injector naming one of the replaced methods that is not at the entry or exits, an
   exit hook that reads local variables or counts returns (`ordinal`, `locals`, `@Local`,
   `@ModifyVariable`), another `@Overwrite`, or an unannotated method of the same signature.
   `@WrapMethod` is not a clash: it wraps whatever the method is. A selector that cannot be
   understood counts as naming every method.
4. On a clash, a mixin in `GIVES_WAY` is removed from the set for that class and one INFO line names
   both mixins. A mixin in `STAYS` is kept and one WARN line names both, so a crash report says
   which two mods met.

A class is transformed once, before it is used, so the choice holds for the whole run. Nothing is
read unless a class has both a SuperChunk mixin and another mod's. Kill switch:
`-Dsuperchunk.compat.overwriteStandDown=false`.

## What gives way and what stays

| | NeoForge 1.21.1 | Forge 1.20.1 |
|---|---|---|
| Registered mixins | 561 | 537 |
| Replace a method | 77 | 71 |
| Give way | 54 | 50 |
| Stay | 23 | 21 |

Each mixin was read before it was listed. One that gives way has no interface other code casts to,
adds no member another mixin or class uses, and shares no state with a mixin on another class that
would be left half set up. What stays, and why:

- Starlight (the light engine), the chunk system and what is built on it (sending, saving, tickets,
  lighting threads), VMP's player tracking: each is replaced as a set.
- Lithium `ai.poi.PoiManagerMixin` and `ai.task.replace_streams.ShufflingListMixin`: other Lithium
  mixins call what they add.
- Lithium `chunk.no_locking`: removes the palette's thread check, which chunks read from several
  threads rely on.
- Lithium `world.chunk_access.ServerChunkCacheMixin`: the chunk lookup the chunk system's hooks sit in.
- `MixinSplineEquality` (below) and the three Distant Horizons patches (fingerprint checked).

`OverwriteStandDownTest` fails the build for a mixin that replaces a method and is in neither list,
for a name in both, and for a listed name that is no longer a registered mixin replacing something.

## Changes that made more of them safe to drop

- **`MixinSplineImplementation`** is split: the faster `apply` and `findIntervalStart` give way;
  the value `equals`/`hashCode` moved to `MixinSplineEquality`, which stays, so splines keep their
  value equality for the density compiler and the GPU kernels' deduplication.
- **`Beardifier.getBuryContribution`** moved out of `MixinStructureWeightSampler` into
  `MixinBeardifierBury`. The main mixin now shadows the method, so the reach tests, tables and GPU
  terms survive when the one replaced method gives way.
- **The beardifier replica** (`compute`) now stands down when any of `getBuryContribution`,
  `getBeardContribution`, `computeBeardContribution` or `isInKernelRange` is hooked, not only
  `compute`: its reach tests skip calls vanilla makes, so a hook that changes what a helper returns
  outside vanilla's range has to see every call.
- **Two threading fixes are no longer replacements.** `RandomizedIntStateProvider.getState` runs
  the game's own method under the provider's lock (upstream replaced it with a copy that reads the
  cached property once); `StructureStart.addReference` is wrapped, counting atomically and then
  calling the original. Another mod's hook in either still applies and runs.

## Redirected calls

The same day's second pass. SuperChunk's jar had 186 `@Redirect`s. Two redirects cannot share one
call, field access or construction: the second is skipped, which stops the game when it is required
(Villager Guard Gunners, GitHub #35) and loses that mod's change when it is not, and a
higher-priority redirect silently takes a lower one's place. A `@ModifyArg` on a redirected call
fails the same way.

The usual cure is `@WrapOperation`, which chains. It is not free: its handler hands the call's
arguments to the original as a boxed array, and on per-block paths that costs more than the redirect
saves (measured on the surface pass in October; `MixinSurfaceDeepRules` and `MixinSurfaceColumnMemo`
carry the note). So the redirects are handled three ways:

| | Redirects | What happens on a clash |
|---|---|---|
| In a mixin that gives way | 72 | the mixin is left out for that class, as for a replaced method |
| Converted to `@WrapOperation` | 9 | both apply; SuperChunk's wraps the other mod's |
| Stay as they are | 105 | one WARN names both mixins |

- **Give way.** A mixin's `@Redirect`s and `@ModifyArg`s are claims like its replaced methods
  (`OverwriteStandDown.sites`). Another mod's `@Redirect`, `@ModifyArg(s)` or `@ModifyReceiver` on
  the same site, in a method both selectors can name, is a clash; two argument changes can share a
  call. 44 redirect-only mixins were read and added to `GIVES_WAY` (43 on Forge): SuperChunk's own
  surface and biome shortcuts, Noisium's fill redirect, C2ME's allocation and random-source
  redirects and its `forEach` loops, and Lithium's self-contained ones. A redirect-only mixin that
  is not listed stays.
- **Converted**, all on cold paths the chunk system or a threading fix must keep: the biome and
  noise-fill executors (`MixinChunkGenerator`, `MixinNoiseChunkGenerator`), the blending check
  (`MixinBlender`), the three chunk-serializer reads (`MixinChunkSerializer`), the fluid tick in
  post-processing (`fluid_postprocessing.MixinWorldChunk`) and `StructureCheck`'s locked iteration
  (`MixinStructureChecker`). Handlers that passed the call through now call `original`.
- **Stay.** Thread-safety redirects inside vanilla structure pieces (strongholds, fortresses,
  temples, mansions), the chunk system's own internals (tickets, chunk sending, saving), Starlight,
  and Lithium features whose mixins share state (hoppers, block tracking, sleeping block entities,
  entity navigation, game events). Nothing else plausibly redirects the first group; a mod that
  redirects the second cannot work with a replaced chunk system anyway; the third is the same code
  as standalone Lithium, which other mods already build against.

## Code that computes instead of calling

Two replaced methods are also computed by SuperChunk code that never calls them, so handing the
method back is not enough:

- **Splines.** Compiled density functions and the GPU kernels evaluate splines themselves. When
  `MixinSplineImplementation` gives way, `MixinNoiseConfig` does not compile that session's routers
  (one WARN); the game's own density functions run, and with them the other mod's hook.
- **Noise samplers.** The GPU kernels compute Perlin noise themselves. When `MixinPerlinNoiseSampler`
  or `MixinOctavePerlinNoiseSampler` gives way, `GpuDfcHook` leaves GPU routing off for the session
  (one WARN). Compiled CPU functions call the real samplers, so they are unaffected.

The aquifer, the beardifier, the material rules and the surface rules were already covered:
`BlockFillHooks`, `DeepSurfaceRules` and `CeilingDepth` stand down for any mixin on those classes.

Not covered, and unchanged by this work: an entry or exit hook in a method the density compiler or a
GPU kernel computes itself (a `HEAD` inject in `CubicSpline.Multipoint.apply`, say) applies without
a clash and is still bypassed by compiled code. That is upstream C2ME's behaviour.

## Tests

A fixture mod (`~/mod_dev/sc-gpu-test/scratch/standdown/fixture`, hand-compiled, one mixin set per
jar) hooks replaced methods the way a clashing mod would; every hook passes its call through and
counts it. Each leg is a dedicated server, a fresh world and an r256 pregen (1,089 chunks, 1,369
hashed), with per-chunk noise-fill and surface hashes compared against the new jar alone.

| Leg | NeoForge 1.21.1 |
|---|---|
| Old jar + mid-method hooks in `PerlinNoise.getValue`, `ImprovedNoise.noise`, `SurfaceRules.Context.updateY`, `Beardifier.getBuryContribution`, `Biome.getTemperature`, `Mth.sin`, `BlockPos.above` | does not start: "cannot inject into Mth::sin(F)F merged by ...MthMixin" |
| New jar + the same | starts; seven mixins left out; all hooks ran; 0 of 1,369 chunks differ |
| New jar + a hook in `CubicSpline.Multipoint.apply` | starts; spline mixin left out, routers not compiled; hook ran; 0 differ |
| New jar + a hook in the aquifer's `computeSubstance` | starts; aquifer mixin left out, fill shortcuts off; hook ran; 0 differ |
| New jar + a hook in `PalettedContainer.acquire` (stays) | WARN names both mixins, then Mixin's own failure, as before |
| New jar + `HEAD` and `RETURN` hooks in `PerlinNoise.getValue` | nothing left out; both ran; 0 differ |
| New jar + `@WrapMethod` around `PerlinNoise.getValue` | nothing left out; wrapper ran; 0 differ |
| Old jar alone against new jar alone | 0 differ |
| New jar, GPU on, no fixture | GPU routing on; 0 of 1,369 surface hashes differ |
| New jar, GPU on + the mid-method hooks | same seven left out; "GPU worldgen is off for this session"; 0 differ |

The zero-difference legs also show that vanilla's methods and the replacements agree, block for
block, for the noise samplers, the spline, the aquifer and the interpreted density functions.

Redirect legs (the "old" jar here is the jar with only the replaced-method change):

| Leg | NeoForge 1.21.1 |
|---|---|
| Old jar + a second `@Redirect` on the fill's `setBlockState`, on `getBlock` in `Biome.shouldFreeze`, on the surface column read, and a `@ModifyArg` on `floorMod` in `BiomeManager.getFiddle` | does not start: "@Redirect conflict. Skipping ...spread_ice.BiomeMixin", then "Critical injection failure" |
| New jar + the same | starts; four mixins left out; the hooks ran; 0 of 1,369 chunks differ |
| Old jar + a priority-1200 `@Redirect` of the noise fill's executor and a `@Redirect` of the post-processing fluid tick | does not start: the fixture's redirect is skipped and fails its injection check |
| New jar + the same | starts; SuperChunk's wraps are in effect (the fixture's handlers are never reached); 0 differ |
| New jar, block entities: reload of a vanilla world with 16 forceloads, flush, stop; and a fresh r500 pregen with flushes every 2 s | 0 chunks lost block entities (1,187 kept); integrity 0 missing, 0 surplus |
| Jar before both changes alone against new jar alone | 0 differ |

Forge 1.20.1 ran the same legs with SRG-named hooks, plus one whose mixin is written with Mojang
names and ships a reference map, as a normally built mod does; results are in
`forge-1.20.1/PORT-NOTES.md`.
