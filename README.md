# Fabrolia

Fabrolia is a performance mod for Minecraft servers that ticks the world on several
CPU cores instead of one. It runs on **Fabric** and **NeoForge**, on dedicated
servers and in singleplayer, and keeps farms, redstone and datapacks working
like in vanilla.

> Fabrolia changes how the game is scheduled at its core. Back up your world and
> test your modpack before you switch.

## How it works

Vanilla Minecraft ticks everything on one thread, so a server with many players
in different places is limited by a single core. Fabrolia splits every dimension
into regions of 8×8 chunks. Loaded regions that touch form an **island**, for
example a player's base and everything around it. By default each island ticks
on its own clock. Different islands can tick entities, block entities and
scheduled ticks at the same time. Within one island both entity modes follow
vanilla insertion order. The island drains the region queues before taking the
entity list, so an entity added during the pass cannot tick out of turn.

Islands share a bounded set of workers. If an island is waiting for its regions,
its worker can run ready work from another region. At most one island tick per
worker is admitted across the pool, including ticks waiting for regions. That
leaves capacity to finish those ticks even when other islands are waiting for
a command on the main thread. Large nearest-entity searches use the same workers
to rank positions; the entity's owner still chooses the target. No extra JVM
arguments are needed.

A copper golem can remember a chest after a teleport to another island. When its
next turn needs both islands, the worker reserves the chest's island before it
starts the turn. The chest's own clock does not advance with the golem. An
unrelated island can keep ticking while a write to that chest waits.
This includes nearby golems that are visible to the chest but are not themselves
ticking. If a required cell belongs to no island, the affected turn waits for
that level's global work instead of treating an island lock as permission to read it.

To compare behavior against a shared clock, start the server with
`-Dfabrolia.syncMode=true`. In this diagnostic mode the server thread visits the
native entity list with region workers paused. Restart without the flag to return
to independent clocks. The old `asyncIslands` config key has no effect.
Vanilla `/tick freeze` pauses autonomous pacing; `/tick step N` runs exactly N
simulation frames. Unfreezing resumes each island's configured rate.

Fabrolia only helps where work can be split: one huge base with all players in it
is still one island. The goal is to preserve vanilla work and its observable order.

Nearby-item searches and serial island entity passes reuse only private working
arrays. Nested searches get separate storage. Neither the lists returned by the
world nor a mob's remembered item are recycled. Buffer sizes limit retained
memory, not how many entities can be checked or ticked.

Fire spread checks reuse the order of players in a dimension until someone joins
or leaves. The game still checks each player's current position and spectator
state. If another mixin targets the player map, its original lookup still runs.

When saved entities arrive while an island is ticking, the section receiving an
entity stays attached until insertion finishes. Moving the last resident out of
that section no longer leaves the loaded entity visible by UUID but missing from
spatial queries and the next save. Other islands keep ticking independently.

## When it helps

Fabrolia gains where work is spread over separate areas, for example players in
different bases. One huge base with everyone in it stays one island. World generation
is C2ME's field, and with piston-heavy redstone the single-threaded light engine
becomes the limit (ScalableLux helps there). Fabrolia combines with Lithium and C2ME.

## Installation

1. Download the Fabrolia jar that matches your loader and Minecraft version (each
   release names the versions it supports).
2. Fabric: also install [Fabric API](https://modrinth.com/mod/fabric-api).
   NeoForge needs nothing else.
3. Put the jar into `mods/` of the server (or of your client for singleplayer) and
   start it. Players joining a server do not need Fabrolia.

Fabrolia works together with Lithium and C2ME. It is not compatible with Moonrise
and Open Parties and Claims. When updating, stop the server and replace the jar;
never keep two Fabrolia jars in `mods/`.

## Commands

Everyone:

| Command | What it does |
| --- | --- |
| `/fabrolia` | Lists the commands you may use. |
| `/fabrolia regions here` | TPS of the island you stand on. |
| `/fabrolia regions tps` | Shows main thread and island TPS above the hotbar (toggle). |
| `/fabrolia regions` | Main thread TPS, islands, regions, entities, and scheduler activity since the regional pool started. |
| `/fabrolia regions list` | Every island on one line. |
| `/fabrolia regions top [count] [mspt\|maxmspt\|lag\|tps]` | The slowest islands. |
| `/fabrolia stats` | Mod status and enabled features. |
| `/fabrolia stats entity [count] [ticks]` | Entities per dimension and type; `ticks` also records their tick times. |

Operators:

| Command | Level | What it does |
| --- | --- | --- |
| `/fabrolia regions player <player>` | 2 | TPS where another player is. |
| `/fabrolia regions playerticks [on\|off]` | 4 | Select the player venue for independent-clock mode. |
| `/fabrolia regions islandentities [vanilla\|parallel]` | 4 | Use serial or adaptive parallel calculations from the next island tick. Neither mode changes tick order. |
| `/fabrolia regions on\|off\|toggle` | 4 | Region threading on or off. |
| `/fabrolia regions rate here <tps>` | 4 | Change an autonomous island's rate. With a shared clock use vanilla `/tick rate`. |
| `/fabrolia regions sprint here <ticks>` | 4 | Advance an autonomous island by a tick count. With a shared clock use vanilla `/tick sprint`. |
| `/fabrolia regions top verbose [count]` | 4 | Raw island figures for diagnosis. |
| `/fabrolia regions debug orderids` | 4 | Item order-ID counters: records, dropped and late records, pending movement-gate skips, forced slot closes, write landings, waits and their timeouts (absent with `-Dfabrolia.orderIds=false`). |
| `/fabrolia regions crossdim [on\|off]` | 4 | Overworld/Nether island coupling. |
| `/fabrolia config reload` | 4 | Reloads `config/fabrolia.toml`. |
| `/fabrolia config toggle` | 4 | Disables or enables Fabrolia. |
| `/fabrolia config synchronizedEntities [add\|remove <entity>]` | 4 | Entity types that always tick on the main thread. |

Diagnostics live under `/fabrolia regions debug`. On Fabric, a permissions mod
that answers Fabric API's permission checks can grant the permissions
`fabrolia:command.regions`, `fabrolia:command.regions.player`,
`fabrolia:command.regions.toggle`, `fabrolia:command.statistics` and
`fabrolia:command.config` instead of the levels. On NeoForge only the levels apply.
With Carpet, `/log tps` shows the main thread and the island you are on.

## Configuration

`config/fabrolia.toml`; the commands above write the same settings.

| Setting | Default | Meaning |
| --- | --- | --- |
| `disabled` | `false` | Turns Fabrolia off without removing it. |
| `enableRegionThreading` | `true` | Enable regional workers; does not select the clock. |
| `enablePlayerTickActor` | `true` | Tick eligible players on their own island in independent-clock mode. |
| `regionWorkerCount` | `-1` | Worker threads; `-1` uses the core count minus two. |
| `islandEntityParallel` | `true` | Allow workers to share Java AI sensor sorts (2,048+ candidates), tracker page preparation and C2ME holder probes. The island owner runs entity ticks and callbacks in tick-list order. `false` keeps these calculations on the calling thread. |
| `fabroliaCrossDimCoupling` | `true` | Overworld and Nether islands that overlap share one clock anchor. |
| `synchronizedEntities` | TNT, item, XP orb | Entity types ticked serially; used only with `enableRegionThreading = false`. |
| `maxThreads` | `-1` | Threads of the helper pool; `-1` uses the core count. |
| `threadPriority` | `4` | OS priority of the worker threads (1 to 10). |
| `fabroliaSpawnLocalCapReservation` | `true` | Parallel spawning reserves a pack's slots in the per-player mob cap. |
| `enableFabroliaVmpTracking` | `true` | Runs VMP's entity tracking on the Fabrolia pool; no effect without VMP. |

Internal switches are not config keys. The `/fabrolia regions debug` toggles and
`/fabrolia config setFabroliaEntitySpawn|setFabroliaRandomTicks|setFabroliaDespawn` change the
running server only and are never saved.

Async island units assign item order IDs automatically. Only the resting-item
movement gate reads the corrected ID. Native entity IDs, experience orbs and
scheduled tick execution retain their usual behavior.

With default pacing and detector write landing, the item order resolver uses
game ticks as its slots. Units from different islands can join the same slot
until Main closes admission three game ticks later. Work arriving after
closure keeps its native IDs. Disabling Main-clock pacing or detector write
landing keeps the wall-time slot clock.

The default resolver carries the depth of a piston event through its follow-up
scheduled ticks. When circuits use successive block events to stagger drops
within a tick, the resolver can use that depth instead of relying only on local
sequence numbers. The event queues and scheduled ticks still run on their
own island workers.

Within a slot, ranking replaces the placement of eligible foreign allocations
and preserves native gaps left by other allocations. Consecutive units of the
same island in a slot share an anchor, and the island's next slot continues
with the step one tick loop gives from the island's last item before it, when
the two slots rank in order. An item uses its native ID while its
rank is pending. A rank can only replace that ID if it agrees with every
movement-gate decision the item has already made.

Only allocations inside a running island unit enter the resolver. Allocations
on Main, on detached or chunk workers, and while loading from disk keep their
native IDs. Ticks unpacked from disk have no transient order tag and sort before
tagged ticks of the same phase and priority. Islands on different clock phases
can still produce a different set of allocations in a slot than a vanilla server.

A producer buffers up to 2,048 entries. Main budgets 16,384 entries each for
draining and ranking and keeps up to 32,768 staged entries between cuts.
An open unit can delay ranking in its slot for up to six slots. Sustained Main
rates below about 4 TPS, stalls longer than the eight-item-tick admission
window and queue overflow can leave affected items on their native IDs. Islands
continue to tick without waiting for the resolver.

Main's writes land on a common tick boundary (write landing). Before a console,
RCON or player command, or a scheduled function that runs on Main, takes its
all-island fence, Main picks the next boundary on the shared grid. Island units
below it start at once and keep their deadlines, units at or beyond it wait,
and Main lets every island finish below the boundary. Every island then sees the
write from the same tick on, as in vanilla's single tick loop. Every wait is
bounded and counted. Main waits at most 150 ms for the islands, then takes the
fence as without landing. An island waits at most 100 ms at a stretch and, over
time, at most a tenth of its running time; then it runs, and the write reaches
it at its own next unit. Time in which an all-island fence holds an island does
not count. An island in which a daylight detector ticked recently also waits
at each 20-tick detector boundary until Main published that tick's inputs.
Islands wait only in ticks in which Main writes and at detector boundaries.
Other work Main does is not landed and reaches each island at its own next
unit, as before: `#tick` function roots, single-island Main claims, packets
handled on Main, autosave, topology changes, command blocks routed to Main
and player lifecycle fences.
`/fabrolia regions debug orderids` reports landings, waits and timeouts.
`-Dfabrolia.landing=false` turns write landing off.

Independent of order IDs, island threads look up loaded chunks in a copy of the
server's visible chunk map instead of taking that map's shared lock. The copy is
published together with the map it copies, so a lookup answers from the map the
server holds at that moment. Each publication of a new chunk map copies it once
more.

With default pacing, island daylight detectors sample on game ticks divisible
by 20, using the inputs Main published for that level and tick. A slow server
frame can delay a refresh in real time while preserving its position in the
game tick sequence. An island can wait for its level's input through write
landing. A refresh whose exact sample is unavailable or older than the eight
retained boundaries is skipped. Detectors outside island units use vanilla's
gate. Island detectors in dimensions with positional sun angles use the
wall-epoch gate.

Disabling Main-clock pacing or detector write landing restores wall-slot
sampling. With `-Dfabrolia.landing=false` its boundary is the slot after Main's
frame. `-Dfabrolia.orderIdSlotDetectors=false` selects the wall-epoch gate for
island detectors.

`-Dfabrolia.orderIds=false` omits the order hooks and their debug commands.
With order IDs enabled, `/fabrolia regions debug orderids` reports resolver
counters. With order IDs and debug commands enabled,
`/fabrolia regions debug slowmain <ms> <frames>` injects a delay on the server
thread.

### Order ID limits

Order IDs take no new shared lock or contended atomic on a hot path. Islands
wait only in the bounded waits of write landing; when a wait runs out, the
affected island or write behaves as without landing. Each limit below names its
own cause. The limits are described with wireless test circuits that compare
two items of a receiver island; a transmitter item on another island shifts
their ID gap from 1 to 2. Measured rates are in the release notes.

1. **Native fallback.** Main ranks a slot after the islands ran it, and an item
   reads its native ID until then. Main below about 4 TPS, a single Main stall
   longer than the eight-item-tick admission window, an island that runs much
   faster than the grid (island-local rate or sprint, so that eight of its item
   ticks pass before Main ranks the slot), or queue overflow leaves the
   affected items on native IDs, so a circuit decodes its native gap.
   Ranking these items in time would need the island to wait for Main.
2. **Slot membership.** With default pacing, a unit's slot is its game tick.
   Work that reaches the resolver after admission closes uses native IDs.
   A write that reaches two islands on different game ticks can still split a
   circuit's allocations across slots. A unit after a split or merge can share
   a tick with its predecessor, in which case it ranks after the predecessor.

   In wall-time mode each island takes a unit's slot from its own deadline on
   the shared grid. Each island's deadlines keep the phase within the
   tick period that its start or its last overload left, so two islands
   usually start their units at different moments of one slot. When a
   transmitter's allocation lands in another slot than the receiver's two, no
   rank puts it between them and the receiver decodes the transmitter-off gap.
   Two triggers do that:
   - A command or a function Main schedules (and a clock it starts) lands
     before the same tick of every island through write landing. Main work
     that is not landed (see write landing), a write whose landing wait ran
     out, and every write with `-Dfabrolia.landing=false` reach each island at
     its own next unit instead; when such work lands between the two islands'
     unit starts, one island reacts in that slot and the other in the next,
     and a clock started that way stays split while it runs.
   - Islands on the same tick of their own clocks fall into adjacent slots
     when a slot boundary lies between their phases, so a clock pair that
     started on the same tick can run one slot apart.

   In wall-time mode, punctual island daylight detectors refresh by slot,
   so both ends start in one slot
   whatever the phases. Re-anchored deadlines (rate change, sprint, pause,
   lost ticks) and an island that reads the grid in the instant a global sprint
   starts can still put one tick of two islands into adjacent slots. An area's
   unit in a slot where it already ran (an island's second unit there, or the
   first unit after a split or merge in its predecessor's last slot) ranks
   after the first unit of every island there. One deadline phase on the
   grid for every island would remove the second trigger for punctual islands,
   but it changes the island scheduler of every server and is not built. One
   shared slot per tick in every case needs islands that agree on their tick,
   that is, wait for each other beyond the bounded landing waits.
3. **Cross-island order inside a slot.** Ranks reorder allocations within a
   slot, but each island's records there keep an anchor at their first native
   ID; there is no single ID sequence across islands. A circuit that compares
   IDs of items from two islands can see a gap that differs from vanilla's and
   from the native one, because each island's IDs are corrected on their own.
   Gaps between items of one island follow vanilla's step, within the limits
   of 5 and one exception: when another island's unit of the previous slot is
   still allocating
   while this island's unit runs, those allocations keep their native width
   inside this island's gaps, so two items of one island in one slot can see
   a gap wider than vanilla's by that count. In one tick loop no allocation of
   another tick lies between them.
   A single sequence would need every rank before any item reads its ID.
4. **Clock phase and start ticks.** Islands follow the server's game time:
   an island never runs a tick the server has not reached, and an island that
   falls behind (pause, stall, a long fence) runs its late ticks back to back
   until it is back at the server's tick. An island whose ticks take longer
   than the server's stays behind until it is lighter again. A
   load or clock started by commands starts at the tick each command lands
   in. Each command waits for its landing, so a burst of separate commands
   that vanilla runs within one tick can straddle a tick boundary here, and
   the sites started by later commands then run one tick later than in
   vanilla. Periodic loads on several islands whose allocations share a slot
   with a circuit's records then put other allocation counts between the
   receiver's records than vanilla, where vanilla's equal counts cancel, and
   the receiver decodes a wrong bit in some cycles. With the exception in 3,
   the same can happen to loads started in one
   tick. Which cycles, and how many, changes from run to run, and the decoded
   values can be ones vanilla never shows. Loads that one function starts so
   that they allocate on other ticks than the circuit decoded like vanilla in
   the tests. Equal offsets would need islands that wait or skip ticks.
5. **Rotated anchors and the step between slots.** An item that read its
   movement gate while its rank was pending keeps that phase. When the in-slot
   gap then needs another phase for its island's first record in the slot, the
   whole group of that island in that slot is rotated, so the observed phase
   and the in-slot gap both stay as in vanilla. An item whose own early read
   does not fit the rotation keeps its read, so its gap to its neighbours can
   differ from vanilla. The island's next slot continues with the step one tick
   loop gives from the island's last item (or last allocation) before it, when
   that slot ranks after the previous one. The step is the native one instead
   when an item of the next slot already read its native phase before its rank
   (it keeps it), after a unit of the island failed or its allocations have a
   gap, when a later slot of the island ranks before an earlier one (an open
   unit of another island can delay the earlier), in the first slot of an
   island split off another one, and when the island ranked nothing for more
   than 1200 slots. Keeping the anchor native would break the in-slot gap or
   flip a decision the item already acted on, taking the rotation over an early
   read would flip that read, and waiting for the earlier slot would make one
   slot wait for another.
6. **Detector seal with wall-slot sampling.** An island that reaches a detector boundary before Main
   published it fixes its input: an island without a detector, or a detector
   island whose wait ran out, reads the input of the frame before the boundary.
   A change Main publishes after that read, still before the boundary, reaches
   detectors at the following boundary, 20 slots later, on every island alike.
   A seal is never replaced by a reader of an earlier boundary: if Main falls
   more than eight boundaries behind while islands are eight boundaries apart,
   the lagging island reads that boundary's live input without a seal, so its
   detectors of that boundary can read different inputs. These guarantees hold
   only within the eight retained boundaries. One input per boundary without
   an unbounded wait for Main means the first reader decides.
7. **Wall-gate detectors.** Island detectors without a retained wall-slot
   boundary sample, in dimensions with positional sun angles or with
   `-Dfabrolia.orderIdSlotDetectors=false` refresh when their own read of world
   time crosses a multiple of 20, with the inputs live at that read. That need
   not be the boundary slot of grid detectors: with write landing off, grid
   detectors refresh one slot after Main's frame, while Main's own detectors
   refresh inside it. The relation of world time to the slot grid also drifts
   with missed or slow Main frames.

### Flat ticks and owner callbacks

With Fabrolia enabled and region threading off, the entity list is taken after the flat spawn jobs finish.
If that list contains a copper golem (including a passenger), its entire pass runs in
insertion order on the server thread: each entity's despawn check stays with its turn.
Nested checks for the same chest use the vanilla opener list; matching coordinates in
different dimensions do not interfere. Two threads checking the same chest at once still
get Fabrolia's older busy fallback on the contending thread. This is not an inventory lock.

`FabroliaIslandApi.executeOnOwner` runs inline under an existing spatial claim.
With a shared clock and regions enabled, other submissions are queued in FIFO
order for an exclusive server-thread turn after the tick. Turning regions off
finishes accepted shared work before its owner retires; new submissions can be
refused during the switch. Accepted work also finishes before a normal shutdown
save. With regions off, the server thread can run a callback inline and other
threads post to its native queue. Do not block a tick thread waiting for queued work.
Region work submitted without a position through `RegionScheduler.enqueueGlobal`
waits for an exclusive server-thread turn. Use `executeOnOwner` when the target
is known so independent work need not wait for this turn.

## Building

Requires the JDK named in `gradle.properties` (`java_version`).

```bash
./gradlew :common:test :fabric:build :neoforge:build
```

Jars are written to `fabric/build/libs/` and `neoforge/build/libs/`. Before
changing code, read [AGENTS.md](AGENTS.md): the contract, the build and test rules
and a map of the code.

## Credits and license

Fabrolia is based on [Async by AxalotL](https://github.com/AxalotLDev/Async), with
thanks to Grider and jediminer543 for MCMTFabric and JMT-MCMT before it.
Licensed under the GPL-3.0, see [LICENSE](LICENSE). Report bugs in the
[issue tracker](https://github.com/DUzzL/fabrolia/issues).
