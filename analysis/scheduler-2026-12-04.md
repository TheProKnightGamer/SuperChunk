# The chunk scheduler — 2026-12-04

The chunk scheduler (FlowSched and the C2ME chunk system built on it) decides which chunk moves to
which status when. A profile of a Chunky pregen with 0.7.0 (CPU mode, r3072, 8 GB heap, 13 workers)
put it at 6.2% of CPU samples and, less expected, at 15.8% of all allocation, which the collector
then pays for (2.3 ms of the 15.2 ms a chunk cost was garbage collection). In a classic superflat
world, where generation itself costs next to nothing, it was 45% of CPU.

About two thirds of both numbers came from one thing: the bookkeeping for a chunk's dependencies.

## Where it went

A generating chunk needs the 288 chunks within 8 of it at `structure_starts` for six statuses in a
row (structure references to features), and a few of the 8 next to it at later statuses. For each
status the scheduler

- built an array of 288 position objects and 288 pairs (twice more after the upgrade),
- took the chunk's dependency lock 288 times to count each one up, and 288 times to count it down,
  each time on a separate record (two arrays and an object per neighbour, about 60 KB per chunk)
  kept in a linked hash map,
- and, for a neighbour it held no ticket on yet, made a ticket object and a callback, looked the
  neighbour up by position in the scheduler's hash table, counted it busy and free again, and added
  the ticket to one of 17 concurrent hash sets the neighbour carried. Giving the ticket back was
  another lookup and another ticket object to find the first with.

Per generated chunk that is about 1,750 count-ups, as many count-downs, and 410 tickets taken and
returned.

## What changed

### Dependencies by slot

`flowsched/scheduler/ItemHolder`, `TicketSet`, `StatusAdvancingScheduler`, `KeyStatusPair`;
`chunksystem/common/NewChunkStatus`, `TheChunkSystem`.

A chunk's dependencies are all inside the 17 x 17 square around it, so each has a slot from 0 to 288.

- **One shared array per status.** A dependency pair now carries its slot, and the same array serves
  every chunk (`NewChunkStatus.slotted`). Nothing is built per chunk.
- **The chunk's side is a byte per status and slot** (`ItemHolder.slotRefs`): whether it holds a
  ticket there and how many of its statuses need it. Asking for the same 288 neighbours again is 288
  byte increments under one lock. The neighbour of each slot is kept in an array beside it, so giving
  a ticket back needs no lookup, and the neighbour table a generation step needs is read from it.
- **The neighbour's side is a bit** (`TicketSet.slotBits`): the slot says whose ticket it is. No
  ticket object, no callback object, no hash set. The whole change is made under the neighbour's
  monitor, so there is no busy count to take and return around it.
- **Waiting is one counter.** An upgrade waiting for dependencies counts the ones that were below
  their status when it asked (`ItemHolder.DependencyWait`). A neighbour that reaches a status tells
  the chunks waiting on it; each checks the report against the neighbour's status (a late report for
  a ticket since given back is dropped) and counts down.
- **Arrays shrink.** A finished chunk keeps only tickets on the 8 next to it, so its arrays are cut
  to the 37 slots between the first and last of those. The 17 ticket sets per chunk are made when
  first used.
- **The neighbour table is built once per chunk** for the six steps that need the wide one
  (`ItemHolder.getDependencyView`), and a narrow one no longer copies 289 entries to read 8.

A dependency array without slots still goes the old way, pair by pair, and both kinds can meet on the
same chunk. `-Dsuperchunk.scheduler.dependencySlots=false` makes every array one of those.

### Smaller things

- **A position cache for neighbour lookups** (`TheChunkSystem.holderCache`): a 64 x 64 window of chunk
  holders by position. A chunk's 288 first lookups mostly find their holder there instead of in the
  hash table (no position object, no hashing). An entry is checked by its position and, under the
  holder's monitor, for having been removed. `-Dsuperchunk.scheduler.holderCache=false`.
- **Downgrades that do nothing** (`ItemStatus.downgradeIsTrivial`): leaving memory, a chunk steps
  down through ten generation statuses whose downgrade hooks return at once. Those steps now run in
  the tick itself, in the same order, without a context and a chain of stages each.
  `-Dsuperchunk.scheduler.trivialDowngrades=false`.
- **The worker that ends a generation step runs the scheduler work it set off**
  (`ChunkSystemExecutors.beginDeferral`) instead of queueing it for another worker: the chunk's next
  tick and the ticks of chunks that waited on it. Only at the end of a task, never in the middle of
  one. `-Dsuperchunk.scheduler.inlineRoots=false`.
- **The shared work queue** (`DynamicPriorityQueue`, `ExecutorManager`): a task carries its own
  priority instead of an entry in a shared hash table, which priorities have tasks is one word of
  bits instead of a counter written on every operation, and workers take tasks while there are any
  and are only woken when some are asleep (it was a semaphore release and acquire per task). Measured
  alone this is about 0.3 microseconds less CPU per task handed over; at 30 to 50 tasks a chunk it
  is the smallest item here. `-Dsuperchunk.scheduler.leanQueue=false`.
- Each tick made two small callback objects; they are made once per chunk now. A tick no longer
  looks its own chunk up to see whether it was removed.

## Checks

**`schedulerRegressionTest`** (standalone, both loaders) gained:

- `checkSlotTables`: one chunk to the top status on a grid shaped like the chunk system's (288
  dependencies at three statuses, some kept after the upgrade, some swapped). What stays loaded, how
  many tickets are held, the trimmed arrays (and their growing back when a rested chunk goes on),
  and that everything unloads. A dependency held below its status: the dependent waits, false
  reports do not end the wait, the real one does. A dependent cancelled while it waits, and asked
  for again.
- `checkBrokenSlotDependency`: a dependency that fails to generate. The chunk waiting on it and a
  chunk waiting on that one both get their futures failed, through slot tickets.
- `checkSlotGrid`: six threads take and return tickets at random statuses on a 12 x 12 grid, a third
  of them given back at once so that upgrades are cancelled half way. Run by key and by slot. Every
  held ticket must get its callback, every context must find its dependencies in place and in the
  slot table, nothing may be printed, and everything must unload.
- `checkQueueEntries`, `checkQueueHandOver`, `checkPoolWakeups`, `checkPoolHandOver`: the queue with
  elements that carry their priority (order, moves between priorities, three producers against three
  consumers and a mover), and the two races the new wake-up has to win, each forced by handing over
  one element at a time.

**Negative controls.** Nine deliberate faults were put into the new code one at a time (a ticket not
returned, a pending dependency not counted, a false report believed, waiters not told, no wake-up, a
worker parking without a last look, a queue bit cleared without looking again, and so on). All nine
make the test fail. Two of them did not at first; `checkQueueHandOver` and `checkPoolHandOver` were
written for those.

**In game** (NeoForge 1.21.1 and Forge 1.20.1, final jars):

- **Chunky r1500 from a fresh world, clean stop** (NeoForge): all 35,721 chunks saved full, the chunk
  holders back to the spawn area afterwards (841), no scheduler error in the log. The same with the
  GPU on (no fall-back to the CPU), with every switch below off, and with only the slots on.
  Forge: all 35,721 full, holders back to 2,209.
- **A player** (mineflayer bot, view distance 12; NeoForge): 40 rounds of eight teleports within
  1,400 blocks, then seven spots, two of them outside the generated area. Every spot fills the whole
  round view (in 3 to 7 seconds, as with the old jar), a minute after the last one the work queue is
  empty, and the server stops cleanly. Run twice with each jar (the note below is about the old
  jar's first run).
- **Block entities** across flush saves every 2 seconds and across a reload: 4,225 full chunks, no
  chunk whose saved block entities differ from its blocks, on both loaders.
- **What a chunk is made from is unchanged.** Two superflat worlds without decoration or structures
  (Tunnelers' Dream and 33 different blocks, 4,225 full chunks each): the old jar and the new one
  save identical worlds (`tools/worlddiff.py`). Overworld, 17,689 chunks: every chunk's noise-fill
  hash and surface hash is the same with both jars (`tools/noisehashdiff.py`).
- A decorated overworld cannot be compared whole: two runs of the *same* jar already differ in about
  10,000 of 101,400 sections of an r512 world, because a tree or a lake at a chunk border depends on
  which neighbour was decorated first. The old jar against the new one differs by the same amount
  (9,921 sections; two runs of the old one: 10,052), in the same kinds of data.

One thing seen and not claimed: in the first player run the old jar ran out of its 4 GB heap at the
fifth spot and the new one did not. In the second run both finished, the old one with the heap full
(4,096 MB in use) and the new one at 3,650 MB. The scheduler now keeps less per loaded chunk (the
live-heap line in the table below), but one crash in two runs is not a measurement.

## Speed

All on a busy box (load 9 to 20), JFR recording, GPU off. CPU per chunk is process CPU between two
points of the run divided by the chunks generated between them; the scheduler line is JFR samples in
scheduler code times the sampling period, per chunk.

**Overworld**, r3072 (148,225 chunks), 8 GB heap, 13 workers, three alternating pairs:

| | 0.7.0 + flat fill | this change |
|---|---|---|
| CPU per chunk | 14.76, 14.69, 15.10 ms | 13.37, 13.10, 13.69 ms |
| of it worker threads | 12.12, 11.93, 12.31 ms | 11.49, 11.22, 11.69 ms |
| of it garbage collection | 2.11, 2.22, 2.27 ms | 1.39, 1.35, 1.48 ms |
| Scheduler per chunk | 566, 553, 589 us | 201, 189, 206 us |
| Whole run | 2:33, 2:31, 2:36 | 2:25, 2:20, 2:27 |
| Scheduler share of allocation | 15.3% | 2.3% |
| Live heap during the run (after a full collection) | 1,114 to 1,159 MB | 842 to 1,009 MB |

On average 14.85 -> 13.39 ms of CPU per chunk (-9.8%). Under a third of that is the scheduler's own
time; the larger part is the collector, which has a sixth less to clear and, more to the point, far
fewer objects that live just long enough to be copied.

**Classic superflat**, r4096 (263,169 chunks), 5 GB heap, 7 workers:

| | 0.7.0 + flat fill | this change (three legs) |
|---|---|---|
| CPU per chunk | 2.41 ms | 1.48, 1.52, 1.29 ms |
| Scheduler per chunk | 775 us | 254, 261, 233 us |
| Whole run | 58 s | 40, 39, 36 s |

Single flat legs vary by 8% or so here. The dependency tables account for all of the difference that
can be told from that noise; the smaller things together are within it, though each shows where it
should in the profile (neighbour lookups in the hash table 22 -> 3 us per chunk, staged downgrades
22 -> 2 + 8 us, and of about 16 batches of scheduler work a chunk sets off, 10 now run in place
and 6 are still queued for the pool).

What a generated flat chunk still costs in the scheduler, roughly: 105 us for the neighbours' side of
its tickets, 50 us in the stages of its upgrades and what they call, the rest in ticks.

**Forge 1.20.1**, the same overworld run (Forge 47.3.0), two alternating pairs:

| | 0.7.0 + flat fill | this change |
|---|---|---|
| CPU per chunk | 15.20, 14.84 ms | 13.18, 13.38 ms |
| of it garbage collection | 2.28, 2.37 ms | 1.47, 1.47 ms |
| Scheduler per chunk | 645, 634 us | 227, 247 us |
| Whole run | 2:33, 2:29 | 2:19, 2:21 |

## Switches

| Property (default true) | Off means |
|---|---|
| `superchunk.scheduler.dependencySlots` | dependencies by position object and hash table, as before |
| `superchunk.scheduler.reuseNeighbourTable` | the neighbour table of a generation step is built for every step |
| `superchunk.scheduler.holderCache` | every first neighbour lookup goes to the hash table |
| `superchunk.scheduler.trivialDowngrades` | every downgrade is staged |
| `superchunk.scheduler.inlineRoots` | scheduler work after a generation step is queued for any worker |
| `superchunk.scheduler.leanQueue` | the work queue and worker wake-up as before |

`-Dsuperchunk.debug.schedStats=true` (with `logging.verbose=true`) logs what the scheduler did every
10 seconds; it now also counts batches queued and run in place, and wake-ups.

## Not done

- **The neighbour's side of a ticket is still the largest item** (about 100 of the 250 microseconds
  a flat chunk now costs in the scheduler). It is cache misses: each of a chunk's 288 neighbours was
  last touched by another worker. Fewer objects per neighbour would cut it by perhaps a third.
- **About a fifth of the tickets are taken twice.** A chunk that stops at an intermediate status
  (because a neighbour needed it there) returns its 288 tickets and takes them again when it goes
  on. Keeping them would save that, but would keep more chunks loaded than vanilla does.
- The stages of an upgrade are still RxJava operators, a few hundred bytes and a microsecond or two
  per status.
