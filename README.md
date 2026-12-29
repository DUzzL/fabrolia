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
into regions of 4×4 chunks. Loaded regions that touch or are less than 128
blocks apart form an **island**, for example a player's base and everything
around it. At view distance 10, players share an island when they are less than
about 530 to 580 blocks apart. By default each island ticks
on its own clock. Different islands can tick entities, block entities and
scheduled ticks at the same time. Within one island, entities tick in vanilla's
order.

Islands share a bounded set of worker threads. No extra JVM arguments are needed.

Vanilla `/tick freeze` pauses autonomous pacing; `/tick step N` runs exactly N
simulation frames. Unfreezing resumes each island's configured rate. The old
`asyncIslands` config key and the old `-Dfabrolia.syncMode` flag have no effect.

## When it helps

Fabrolia gains where work is spread over separate areas, for example players in
different bases. One huge base with everyone in it stays one island. World generation
is C2ME's field, and with piston-heavy redstone the single-threaded light engine
becomes the limit (ScalableLux helps there).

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
| `/fabrolia status` | Which optimizations are running, off, or suspended, and why. |
| `/fabrolia regions here` | TPS of the island you stand on. |
| `/fabrolia regions tps` | Shows main thread and island TPS above the hotbar (toggle). |
| `/fabrolia regions` | Main thread TPS, islands, regions, entities, and scheduler activity since the regional pool started. |
| `/fabrolia regions list` | Every island on one line. |
| `/fabrolia regions top [count] [mspt\|maxmspt\|lag\|tps]` | The slowest islands. |
| `/fabrolia stats` | Main thread tick time, entity count and helper pool size. |
| `/fabrolia stats entity [count] [ticks]` | Entities per dimension and type; `ticks` also records their tick times. |

These commands name players only on your own island, and only players you can see. Another
island is shown by its name or a handle such as `ow-7g42`, without coordinates. Level 2
(`fabrolia:command.regions.player`) shows who is on every island.

Operators:

| Command | Level | What it does |
| --- | --- | --- |
| `/fabrolia regions player <player>` | 2 | TPS where another player is. |
| `/fabrolia regions playerticks [on\|off]` | 4 | Tick eligible players on their own island (`on`) or on the server thread (`off`). |
| `/fabrolia regions islandentities [vanilla\|parallel]` | 4 | Use serial or adaptive parallel calculations from the next island tick. Neither mode changes tick order. |
| `/fabrolia regions on\|off\|toggle` | 4 | Region threading on or off. |
| `/fabrolia regions rate here <tps>` | 4 | Change an autonomous island's rate. Islands never run ahead of the server's tick, so a rate above the server's tick rate runs at the server's rate. |
| `/fabrolia regions sprint here <ticks>` | 4 | Advance an autonomous island by a tick count. It then goes on at the server's rate. |
| `/fabrolia regions top verbose [count]` | 4 | Raw island figures for diagnosis. |
| `/fabrolia regions debug orderids` | 4 | Item order-ID counters: records, dropped and late records, pending movement-gate skips, forced slot closes, write landings, waits and their timeouts (absent with `-Dfabrolia.orderIds=false`). |
| `/fabrolia regions crossdim [on\|off]` | 4 | Overworld/Nether island coupling. |
| `/fabrolia functions plan` | 4 | How the tick functions of datapacks are split among the islands, line by line. |
| `/fabrolia config reload` | 4 | Reloads `config/fabrolia.toml`. |
| `/fabrolia config toggle` | 4 | Disables or enables Fabrolia. |
| `/fabrolia config synchronizedEntities [add\|remove <entity>]` | 4 | Entity types that tick serially when region threading is off. |

Diagnostics live under `/fabrolia regions debug`. On Fabric, a permissions mod
that answers Fabric API's permission checks can grant the permissions
`fabrolia:command.regions`, `fabrolia:command.regions.player`,
`fabrolia:command.regions.toggle`, `fabrolia:command.functions`,
`fabrolia:command.statistics` and `fabrolia:command.config` instead of the levels. On NeoForge only the levels apply.
With Carpet, `/log tps` shows the main thread and the island you are on. The script
function `game_tick()` ends with a script error: it would run a whole server tick inside
the running one.

Vanilla's `/tick query` and other mods see the tick time of the main thread only. ServerCore's
dynamic settings, for example, do not react to an island that cannot keep up.

### Optimization status

Run `/fabrolia status` from the console or in game. **On** means the optimization is
available when there is suitable work. **Off** means it is switched off or does not
apply in the current mode. For example, flat-mode despawn is off with region threading.
**Suspended** means it is enabled, but a mod or a missing prerequisite keeps it from running. The
reason appears on the same line, including whether a restart is required. For example,
an unreviewed mixin in natural spawning keeps idle workers from probing spawn attempts;
the island still spawns mobs itself.

The parallel mob pass and cache placement are on by default. Mobs whose paths can
touch take turns in list order, so a push can move the next mob in the same tick.
Other mobs can still run in parallel. Existing settings are kept.
`/fabrolia status` shows the share of mob turns that used the parallel path and
the actual worker placement. `/fabrolia regions islandcrowd on` or `off` changes the
saved mob setting for the next restart. The status line shows any pending change.
The same startup setting enables island random-tick screening. The chunk and
spawn-attempt counts tell you how much work has used those screening paths.

The console warns when an optimization is suspended and reports when it runs again.
Repeated compatibility changes are combined into at most one notice per minute per
optimization. Commands that change a setting log who did it. Use `/fabrolia regions`
for scheduler activity and the per-dimension island breakdown.

## Configuration

`config/fabrolia.toml`; the commands above write the same settings.

| Setting | Default | Meaning |
| --- | --- | --- |
| `disabled` | `false` | Turns Fabrolia off without removing it. |
| `enableRegionThreading` | `true` | Enable regional workers; does not select the clock. |
| `enablePlayerTickActor` | `true` | Tick eligible players on their own island. |
| `regionWorkerCount` | `-1` | Worker threads; `-1` uses the core count minus two. |
| `regionWorkerCores` | `"cache"` | Groups workers and mob helpers by shared L3 cache within the server CPU mask. Requires 64-bit Linux and at least two cache groups. Otherwise, or if placement fails, workers run unpinned and `/fabrolia status` shows `off` and the reason. Set `"off"` to disable. Restart required. NeoForge: `[regions]`. |
| `islandCrowdParallel` | `true` | Shares mob turns within each island. Set `false` for a single worker per island. Restart required. NeoForge: `[islands]`. |
| `islandEntityParallel` | `true` | Allow workers to share Java AI sensor sorts (2,048+ candidates), tracker page preparation and C2ME holder probes. The island owner runs entity ticks and callbacks in tick-list order. `false` keeps these calculations on the calling thread. |
| `fabroliaCrossDimCoupling` | `true` | Overworld and Nether islands that overlap share one clock anchor. |
| `synchronizedEntities` | TNT, item, XP orb | Entity types ticked serially; used only with `enableRegionThreading = false`. |
| `maxThreads` | `-1` | Threads of the helper pool; `-1` uses the core count. |
| `threadPriority` | `4` | OS priority of the worker threads (1 to 10). |
| `fabroliaSpawnLocalCapReservation` | `true` | Parallel spawning reserves a pack's slots in the per-player mob cap. |
| `enableFabroliaVmpTracking` | `true` | Runs VMP's entity tracking on the Fabrolia pool; no effect without VMP. |

Internal switches are not config keys.
`/fabrolia config setFabroliaEntitySpawn|setFabroliaRandomTicks|setFabroliaDespawn` change the
running server only and are never saved.

### JVM flags

None are needed. These change behaviour for testing or diagnosis:

| Flag | Effect |
| --- | --- |
| `-Dfabrolia.landing=false` | Turns write landing off: islands keep their own clocks on the wall-time grid. |
| `-Dfabrolia.orderIds=false` | Omits item order IDs, their hooks and their debug commands. |
| `-Dfabrolia.orderIdSlotDetectors=false` | All daylight detectors use the wall-epoch gate. |
| `-Dfabrolia.debugCommands=true` | Adds test commands under `/fabrolia regions debug`: `wedgemain <ms>` stalls the server thread once, `slowmain <ms> <frames>` slows its next frames (needs order IDs), `softcutlate <player> [mode]` reproduces a player edge case. |

### Item order IDs and write landing

Some redstone builds, such as wireless circuits made of items, depend on the order
in which vanilla's single tick loop creates entities and applies commands. Fabrolia
keeps that order across islands where it can: items created in an island tick get
order IDs ranked like vanilla's, and console, RCON and player commands and the
functions the server schedules reach every island from the same tick on. Every wait
for this is bounded; when one runs out, the affected island or command behaves as
without it.

<details>
<summary>How order IDs and write landing work, and their limits</summary>

Async island units assign item order IDs automatically. Only the resting-item
movement gate reads the corrected ID. Native entity IDs, experience orbs and
scheduled tick execution retain their usual behavior.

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
tagged ticks of the same phase and priority. For piston chains the rank also
distinguishes waves of block events: events already waiting precede those
posted by their callbacks. Scheduled descendants keep the initiating event's
wave even across long delays. For clocks that settle into the same rhythm,
the last change in scheduling takes precedence over the original wave.
Earlier changes are not retained. This does not define a global order within a wave.
Islands on different clock phases can still produce a different set of
allocations in a slot than a vanilla server.

A producer buffers up to 2,048 entries. Main budgets 16,384 entries each for
draining and ranking and keeps up to 32,768 staged entries between cuts.
An open unit can delay ranking in its slot for up to six slots. Islands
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

Island daylight detectors use the inputs of their shared 20-tick boundary:
Main's inputs of the tick with world time divisible by 20, as in vanilla. An
island reads them in its own unit of that tick, also while it runs behind Main.
Inside the boundary tick, work of different islands does not run in vanilla's
order. An island that misses a boundary refreshes on its next unit. Detectors
outside island units and in dimensions with positional sun angles use the
wall-epoch gate. An island more than eight boundaries behind Main keeps its own
boundaries, but reads the live input there. With
`-Dfabrolia.landing=false` islands keep their own clocks and the boundary is a
20-slot boundary of the wall-time grid: the slot after Main's frame with world
time divisible by 20, one slot after the wall-epoch gate, so that a clock a
function starts keeps its tick parity to the detectors.

#### Order ID limits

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
2. **Slot membership.** A unit's slot is its game tick, so every island's unit
   of one tick shares a slot, also while Main runs behind its schedule. When a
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
   - An island that lags Main by three ticks or more can find the slot of
     its tick closed and takes the oldest open slot, together with later ticks
     of other islands. An island that runs ahead of Main (a local sprint)
     shares Main's tick in rounds. With `-Dfabrolia.landing=false` islands
     keep their own clocks and take a unit's slot from their own deadline on
     the shared wall-time grid; islands on the same tick then fall into
     adjacent slots when a slot boundary lies between their deadline phases,
     and a lagging Main splits one tick between the moments the islands start
     it.

   Circuits triggered by island daylight detectors are not affected while no
   island lags: both ends refresh in the same tick and slot. On the wall-time
   grid, re-anchored deadlines (rate change, sprint, pause, lost ticks) and an
   island that reads the grid in the instant a global sprint starts can still
   put one tick of two islands into adjacent slots. An area's unit in a slot
   where it already ran (an island's second unit there, or the first unit
   after a split or merge in its predecessor's last slot) ranks after the
   first unit of every island there. In the tests, native IDs alone decoded
   these circuits as off in most cycles, and order IDs never decoded a cycle
   wrong whose native IDs were right. Ranking a lagging island's unit in its
   own tick would need Main to keep that slot open for it, which delays the
   ranks of every island.
3. **Cross-island order inside a slot.** Ranks reorder allocations within a
   slot, but each island's records there keep an anchor at their first native
   ID; there is no single ID sequence across islands. A circuit that compares
   IDs of items from two islands can see a gap that differs from vanilla's and
   from the native one, because each island's IDs are corrected on their own.
   Block events run per island as well: their waves rank across islands (first
   block events before those that they cause, as in vanilla), but block events
   of one wave on two islands have no common order.
   Gaps between items of one island follow vanilla's step, within the limits
   of 5 and one exception: when another island's unit of the previous slot
   (an island one tick behind) is still allocating
   while this island's unit runs, those allocations keep their native width
   inside this island's gaps, so two items of one island in one slot can see
   a gap wider than vanilla's by that count. In one tick loop no allocation of
   another tick lies between them.
   A single sequence would need every rank before any item reads its ID.
4. **Clock phase and start ticks.** Islands follow the server's game time:
   an island never runs a tick the server has not reached, and an island that
   falls behind (pause, stall, a long fence) runs its late ticks back to back
   until it is back at the server's tick. An island whose ticks take longer
   than the server's stays behind until it is lighter again; if it is then more
   than 1 second and 20 ticks behind, it skips them, as a vanilla server does
   ("Can't keep up!" in the log). A
   load or clock started by commands starts at the tick each command lands
   in. Each command waits for its landing, so a burst of separate commands
   that vanilla runs within one tick can straddle a tick boundary here, and
   the sites started by later commands then run one tick later than in
   vanilla. Periodic loads on several islands whose allocations share a slot
   with a circuit's records then put other allocation counts between the
   receiver's records than vanilla, where vanilla's equal counts cancel, and
   the receiver decodes a wrong bit in some cycles; with the second trigger
   of 2 and the exception of 3 the same can happen to loads started in one
   tick. Which cycles, and how many, changes from run to run, and the decoded
   values can be ones vanilla never shows. Loads that one function starts so
   that they allocate on other ticks than the circuit decoded like vanilla in
   the tests. The same offset makes an island read the detector boundary at
   another tick of its own clock. Equal offsets would need islands that wait
   or skip ticks.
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
6. **Detector seal.** An island that reaches a detector boundary before Main
   published it fixes its input: an island without a detector, or a detector
   island whose wait ran out, reads the input of the frame before the boundary.
   A change Main publishes after that read, still before the boundary, reaches
   detectors at the following boundary, 20 ticks later (20 slots of the
   wall-time grid with `-Dfabrolia.landing=false`), on every island alike.
   A seal is never replaced by a reader of an earlier boundary: if Main falls
   more than eight boundaries behind while islands are eight boundaries apart,
   the lagging island reads that boundary's live input without a seal, so its
   detectors of that boundary can read different inputs. These guarantees hold
   only within the eight retained boundaries: an island further behind Main
   than that (slowed down by an admin, or overloaded) reads the live input at
   each of its boundaries. One input per boundary without an unbounded wait for
   Main means the first reader decides.
7. **Wall-gate detectors.** Detectors outside island units, in dimensions with
   positional sun angles or with `-Dfabrolia.orderIdSlotDetectors=false` refresh
   when their own read of world time crosses a multiple of 20, with the inputs
   live at that read. That need not be the boundary slot of grid detectors:
   with write landing off, grid detectors refresh one slot after Main's frame,
   while Main's own detectors refresh inside it. On the wall-time grid the
   relation of world time to the slots also drifts with missed or slow Main
   frames.

</details>

## For mod developers

With regions enabled, the entities, block entities, scheduled ticks and players of a
region tick on a worker thread, and several regions tick at the same time.
`MinecraftServer.isSameThread()` is false there. For your mod this means:

- State kept once per server (a static map, a "currently inside this call" field) is used
  by several threads. Use a concurrent collection or a `ThreadLocal`. Data attachments of a level
  or of the server can be read and set from every tick, but reading a value and setting a new one
  are two steps: another region can come in between.
- A tick may change the blocks and entities around it. A vanilla call that reaches farther (a
  command, a teleport to another dimension, a respawn, damage to a distant mob, items or
  experience for a distant player, a block in another region) runs on the server thread while
  the tick waits for it. The result is the same as in vanilla, but every other region has to
  stop for it. If the work need not happen at once, hand it over with `MinecraftServer.execute`.
  Always hand it over when it changes an `ItemStack` of a distant player in place or works on
  that player's ender chest: Fabrolia does not notice either.
- A task that a tick gives to the server and waits for (`MinecraftServer.submit`,
  `executeBlocking`, `CompletableFuture.supplyAsync` with the server as executor) runs inside
  that call, as on the server thread. A task given with `execute` runs a little later on the
  server thread.
- Code in a server or level tick event, a task given to the server and a packet handler run
  on the server thread, beside the ticking regions. Once such code has changed the world, the
  server thread waits for every region whose entities, items or block entities it reads or
  whose blocks it changes, and holds them until the code returns. The result stays exact, but
  the wait costs time. If you know the place, hand the work to its owner instead with
  `FabroliaIslandApi.executeOnOwner`.
- A thread that your mod starts itself waits when it changes a player (a teleport, a respawn, a
  game mode, a ride, an advancement) or saves the world: the server thread makes the change as
  one of its tasks. Never let the server thread wait for such a thread; the call then gives up
  after 30 seconds. For blocks and other entities use `FabroliaIslandApi.executeOnOwner`.

A `SpawnPlacements` predicate can run on several threads at once, as during world generation: it should
only read the world and use the random source it is given. A mixin in `NaturalSpawner` or
`SpawnPlacements`, or a listener of NeoForge's `SpawnPlacementCheck` or `PotentialSpawns`, runs on the
thread of the region, but keeps idle workers from helping with natural spawning.

Fabrolia does this work itself, so a mixin inside one of these vanilla methods has no effect; hook
their caller instead: `SimpleCriterionTrigger.trigger`, `NaturalSpawner.createState`,
`NaturalSpawner.SpawnState.canSpawn` and `afterSpawn`, `Raids.tick`,
`ServerChunkCache.broadcastChangedChunks`, `EntityTickList`, `EntityLookup.add` and `remove`,
`Entity.handlePortal`, `Entity.getInBlockState`, `PoiManager.take`, `RedstoneTorchBlock.tick`, `doTick`
of the nearest-entity, item and player sensors, `ServerPlayer.saveEnderPearls`,
`PlayerAdvancements.save` and `ServerStatsCounter.save`.

`FabroliaIslandApi.executeOnOwner` runs inline under an existing spatial claim.
With regions enabled, other submissions go to the queue of the region that owns
the position. Turning regions off finishes accepted work before its owner
retires; new submissions can be refused during the switch. Accepted work also
finishes before a normal shutdown save. With regions off, the server thread can
run a callback inline and other threads post to its native queue. Do not block a
tick thread waiting for queued work.
Region work submitted without a position through `RegionScheduler.enqueueGlobal`
waits for an exclusive server-thread turn. Use `executeOnOwner` when the target
is known so independent work need not wait for this turn.

## Building

Requires the JDK named in `gradle.properties` (`java_version`).

```bash
./gradlew :common:test :fabric:build :neoforge:build
```

Jars are written to `fabric/build/libs/` and `neoforge/build/libs/`. Before
changing code, read [CONTRIBUTING.md](CONTRIBUTING.md) for the rules of a pull
request and [AGENTS.md](AGENTS.md) for the contract and a map of the code.

## Credits and license

Fabrolia is based on [Async by AxalotL](https://github.com/AxalotLDev/Async), with
thanks to Grider and jediminer543 for MCMTFabric and JMT-MCMT before it.
Licensed under the GPL-3.0, see [LICENSE](LICENSE). Report bugs in the
[issue tracker](https://github.com/DUzzL/fabrolia/issues).
