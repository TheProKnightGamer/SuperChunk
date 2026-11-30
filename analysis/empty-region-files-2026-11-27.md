# Empty region files around a generated area — 2026-11-27

Noticed while comparing a SuperChunk world with a vanilla one: a SuperChunk pregen left 0-byte
`r.x.z.mca` files in a ring one region out from the regions that hold chunks (36 files against 16
in one r768 test). Vanilla left none. They are harmless to the game, which reads an empty region
file as "no chunks", but they are litter, and tools that read region files directly can trip on
them (`tools/worlddiff.py` did).

## Cause

Two things meet.

1. **The game creates a region file when it looks one up.** `RegionFileStorage.getRegionFile` opens
   the file with `CREATE` for reads as well as writes. Vanilla rarely shows it, because it soon
   saves a chunk into every region it has read from.
2. **The chunk system asks about regions vanilla never reads.** When a chunk is loaded with
   `asyncSerialization` on, `ReadFromDiskAsync` fetches the old-chunk (blending) bits of every
   region within 7 chunks of it (`BlendingInfoUtil`), so that `Blender.of` never has to wait on
   disk from a worldgen thread. It does this for every chunk it loads, including the outermost
   ones that only get structure starts. Vanilla asks the same question only from chunks that reach
   the biome stage.

A generated area is surrounded by 11 rings of chunks at lower stages (structure starts needs 8,
on top of the 3 the biome stage reaches). Vanilla's blending question reaches 3 + 7 = 10 chunks
past the area, inside the rings it saves anyway. SuperChunk's reaches 11 + 7 = 18, which is 7
chunks past anything that is ever saved. Each of those lookups scanned 1,024 chunk slots of a
region that does not exist, and created its file.

The numbers fit exactly (Nether, pregen centred on 0,0, saved chunks reach the edge + 11 in
every leg):

| Pregen | Edge + 18 | Predicted | Found |
|---|---|---|---|
| r208 (chunks -13..13) | 31 | no region beyond -1..0 touched | 0 empty files |
| r224 (-14..14) | 32 | regions x = 1 and z = 1 only | 5 empty: (1,-1) (1,0) (-1,1) (0,1) (1,1) |
| r240 (-15..15) | 33 | the whole ring | 12 empty |
| r256 (-16..16) | 34 | the whole ring | 12 empty |
| r256 without SuperChunk | | | 0 empty |

The same lookup-creates-a-file rule left an empty `poi/r.x.z.mca` for every region in dimensions
with no points of interest; vanilla does that too (4 files in both at r256).

Forge 1.20.1 ships with `asyncSerialization` off, so it showed none of this by default; with it
on, the old jar left the same 12 files.

## Change

A read no longer creates a region file (`chunkio/ExistingRegionFiles`,
`MixinRegionFileStorageExisting`, two call sites in `C2MEStorageThread`). A region file that does
not exist holds no chunks, so a read or scan answers "not on disk" and a delete has nothing to
clear. Only a write creates the file.

- The check sits inside the game's own `getRegionFile`, after its cache lookup, on the path the
  game computed (`@Local Path`), so nothing assumes how region files are named. It acts only
  during SuperChunk's lookup; the game's own callers never see a null.
- Only a file known to be absent is skipped (`Files.notExists`); if that cannot be determined
  the game opens it as before.
- It stands down, and reads create files as in vanilla, when another mod has a mixin in
  `RegionFileStorage` or `RegionFile`: such a mod may keep chunks somewhere the game's path does
  not name. Both classes joined the probe; `ForeignHooks.classState` is the class-level check.
- The blending lookup itself is unchanged. It still runs for every loaded chunk, which is what
  makes it safe; for a missing region it now costs 1,024 file-existence checks once.
- Switch: `-Dsuperchunk.chunkio.existingRegionLookup=false`.

Not covered: with the storage rewrite turned off (`c2me` chunk IO disabled) the game's own
`IOWorker` reads, and creates files, as vanilla does.

## Tests

Nether, pregen centred on 0,0, fresh world per leg. "Before" is the jar without this change.

| Leg | NeoForge 1.21.1 | Forge 1.20.1 (`asyncSerialization` on) |
|---|---|---|
| Before, r256 | region 16 files, 12 empty; poi 4 empty | 16 files, 12 empty; poi 4 empty |
| After, r256 | 4 files, 0 empty; poi 0 files | 4 files, 0 empty; poi 0 files |
| After, r224 | 4 files, 0 empty | 4 files, 0 empty (default settings) |
| After + a fixture mod hooking `getRegionFile` | stands down (one INFO line naming the fixture); 12 empty again; the hook ran | stands down, hook ran |
| Saved chunks and their extent | 3,025, edge + 11, same before and after | same |
| Reload: four marker blocks in four regions, flush, stop, boot the same world | 4 of 4 found; a second pregen finds every chunk (0 s) | 4 of 4; 0 s |
| Per-chunk noise-fill and surface hashes, before against after, overworld r256 | 0 of 1,369 differ | 0 of 1,369 differ |

Tools: `~/mod_dev/sc-gpu-test/scratch/regionprobe` (`rp.sh` lists a leg's region, poi and
entities files and the extent of saved chunks; `reload.sh` is the marker test; fixture `j` in
`standdown/fixture`).
