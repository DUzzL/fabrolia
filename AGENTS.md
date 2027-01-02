# Fabrolia — agent guide

Fabrolia is a Minecraft 26.4 server mod for Fabric and NeoForge that ticks the world in
parallel. It splits each dimension into fixed regions of 4×4 chunks. Populated regions
that touch form an **island**. Every island runs its own tick (a **unit**) on a
`Fabrolia-Region-Worker` thread, while the Server thread (**Main**) keeps the global
lane, commands, players joining and leaving, and the fences that let it touch island
state. By default every island also keeps its own clock (**async islands**), and players
tick on their own island (**A5 player ticks**).

This file is the entry point for people and coding agents working on the repository:
the contract every change must keep, how to build and test, and a map of the code.

## 1. The contract

- **Vanilla parity.** Players, redstone, farms and datapacks must behave exactly as in
  vanilla. TPS gained by skipping, reordering or duplicating vanilla work is a bug. A
  timing deviation that cannot be avoided (for example "at most one island tick later")
  must be deliberate, named in a code comment and listed in the release notes.
- **Ownership.** A thread touches a chunk, entity or block entity only while it owns it.
  An island unit owns the chunks of its cells (core and halo). Main owns global-lane
  chunks, and an island's chunks only while it holds that island's claim
  (`IslandCommands.mainClaim` / `tryMainClaim`) or all claims (a fence, see §5). Vanilla
  structures inside a chunk (block-entity maps, sections, tick containers) are not
  thread-safe: Main reading a running island's chunk is a crash, not a race to tolerate.
- **Fail loud.** Fix causes. Stuck or impossible states end in the fail-stop path
  (`RegionScheduler.publishFatalAndSelectWinner`, §9). Never swallow an exception, retry
  to hide a race, or special-case the symptom.
- **Proof.** Unit tests alone do not prove a threading or performance change. Run the
  runtime checks in §3, and compare profiles of the old and the new jar for performance
  claims.

## 2. Build and test

```bash
export JAVA_HOME=/path/to/jdk-25              # the JDK named by java_version in gradle.properties
./gradlew :common:test :fabric:build :neoforge:build
./gradlew :common:test --tests '*GlobalBlockUpdateDrainTest'      # while iterating
```

- Versions live in `gradle.properties` (`version`, `minecraft_version`, loader and
  compat mod versions). Release versions: `tools/release/release_version.py`; a minor
  release increments the middle number and resets the patch, a bugfix increments the
  patch.
- Jars: `fabric/build/libs/fabrolia-alpha_<major>.<minor>.<patch>.jar` and the NeoForge
  jar in `neoforge/build/libs/`. Jars must stay at class file major 69 (Java 25).
- All unit tests must pass. `:fabric:build` runs `:common:test` first, so a red
  test also blocks the jar. `fabric/build.gradle` also runs `verifyPlayerTickArchitecture`
  (`buildSrc`) on `build`.
- Many test classes are **wiring tests**: they read Java source or bytecode and
  assert exact strings, method names, call counts or instruction order (`*WiringTest`,
  `ResidualFailStopWiringTest`, `PlayerTickV2WiringTest`, …). They pin invariants that
  are hard to test behaviourally (fail-stop shape, lock order, publication order). When
  a refactor breaks one, check that the invariant it names still holds, then update the
  test in the same commit. A red wiring test after a pure rename is expected; after a
  logic change it is a warning.
- Mixins are not applied in unit tests. Tests that need a vanilla object without running
  its constructor allocate it with `Unsafe.allocateInstance` and set fields reflectively
  (`TestUnsafe`).
- Tests that need external jars (Carpet, Lithium, the mod jars of `-Pfabrolia.modJars`) skip when the jar is absent.
- `DocumentationReferencesTest` fails when this file names a class, `*.java` file or
  `*Test` that does not exist. Keep the names below current when you rename code.

## 3. Verify at runtime

- Fault-injection and stress subcommands of `/fabrolia regions debug` (`wedgemain`, `slowmain`,
  `softcutlate`)
  exist only on a server
  started with `-Dfabrolia.debugCommands=true` (`RegionCommand.DEBUG_COMMANDS`); `slowmain` also
  needs order IDs enabled (absent with `-Dfabrolia.orderIds=false`).
- `tools/stability/`: live server cases, each compared with vanilla, on the profiles
  `vanilla`, `fabric`, `c2me`, `lithium`, `ppps` and `stack` (`run.py`). `CANARIES` are known
  open reproductions. CI runs it (`fabrolia-stability.yml`) when the repository variable
  `MC_EULA` is `true`.
- Farm parity needs a vanilla run next to the Fabrolia run, with a real protocol client:
  Carpet bots tick at a different point than real players.
- `tools/spark/`: `spark2md.py` summarises a spark profile, `sparkwin.py` compares lag
  windows, `frames.py` compares changed frames between two profiles. Record all threads
  (`/spark profiler start --thread * --interval 4`).
- Every change touching runtime code: tests plus a functional run. Threading or
  performance changes: also a profile of the old and the new jar with the same scenario.

## 4. Repository layout

- `api/`: concurrent fastutil-style collections
  (`api/src/main/java/com/axalotl/fabrolia/api/fastutil/`) and spawn views.
- `common/`: all of the logic, mixins and tests.
- `fabric/`, `neoforge/`: loader entrypoints, config persistence, loader-specific
  mixins and platform hooks (`PlatformUtils` service implementations).
- `buildSrc/`: shared Java and release conventions (`fabrolia-java`, `fabrolia-release`)
  and verification tasks such as `VerifyPlayerTickArchitectureTask`.
- `tools/`: the stability harness, spark and release tooling (§3).
- `README.md`: the user-facing overview (§13).
- Not versioned: `docs/`, `CHANGELOG.md`, `CLAUDE.md`,
  `AGENTS.local.md`, `.claude/`, `release/`. Local agent notes go into
  `AGENTS.local.md`.

Path abbreviations used below:
- `C/` = `common/src/main/java/com/axalotl/fabrolia/common/`
- `T/` = `common/src/test/java/com/axalotl/fabrolia/common/`. A test listed without a
  directory is in `T/regions/`.

## 5. Threads and execution model

| Thread | Created by | Runs |
|---|---|---|
| `Server thread` (physical **Main**, vanilla) | vanilla | Server loop, level ticks, the global lane, every Main FIFO, fences. Use `RegionalPlayerEntityTicksV2.isPhysicalServerThread` to check for it. |
| `Fabrolia-Region-Worker-N` | `RegionWorkerPool.start` → `new RegionWorkerThread(...)`. Pool size is `FabroliaConfig.getRegionWorkerCount()`. Started from `RegionScheduler.start`. | Island units, entity-phase region tasks, global/main-safe group tasks. Main loop is `RegionWorkerPool.workerLoop` → `workOnceBody`. |
| `Fabrolia-Tick-Pool-Thread-N` | `C/ParallelProcessor.java` (`setupThreadPool`, `FabroliaForkJoinWorkerThread`, in the server thread's ThreadGroup, by which NeoForge tells the logical side) | ForkJoin helper pool. Runs the flat (regions-off) entity path and parallel helpers such as `TrackingViewerPass`, the tracker index apply and the parallel spawn census. |
| `Fabrolia-Rate-Pacer` | `TemporalControl` (`Pacer.ensureStarted`) | Fires ordinary async island units at each island's rate. |
| `Fabrolia-Save-IO-N` (≤4) | `C/save/AsyncSaveWriter.java` | Player/level/advancement/stats file writes. |
| Netty / c2me threads | vanilla / c2me | Fabrolia only publishes onto them. Netty: `FabroliaConnectionEventLoop.fabrolia$enqueueEventLoopTask`, `ConnectionOutbox`. c2me: `C/mixin/c2me/FabroliaC2meServerLevelActorThreadMixin.java`. |

Core concepts and the classes that own them:
- **Region** (`C/regions/Region.java`): one fixed 4×4-chunk grid cell (`RegionGrid`, `DEFAULT_SHIFT=2`) with a task queue drained by one worker at a time. Claimed with `Region.tryClaim` / `release`. The grid never merges. Regions are created lazily and reclaimed by `ThreadedRegionizer` (`regionForGridKey`, `evictIdle`). Lifecycle is in `RegionState`.
- **Island** (`C/regions/IslandRegistry.java`, `PIsland`): persistent identity for a connected group of populated cells. Islands are separated by at least two empty cells, so by 8 unloaded chunks (128 blocks). Each owns one cell around its core (halo). While a chunk is loaded nearer than that, the unit waits for the rebuild that joins it (`IslandScheduledTicks.hasOpenPopulatedFrontier`). The BFS result is `RegionizedServer.Island`. Merges and splits happen in `IslandRegistry.applyRebuild` / `applyRebuildCells`.
- **Domain / timeline** (`C/regions/EpochDomain.java`): epoch, entity barrier and L-clock (`unitGameTime`). There is one domain per island plus the level's `RegionizedServer.globalDomain`. Domain reassignment happens only at safe points (`RegionizedServer.assignDomain`, `rebaseDomainEpochAtSafePoint`).
- **Unit** (`C/regions/IslandTickUnit.java`): one island tick, run as a coordinator task on a worker. Chain: `submitUnit` → `submitStampedEntered` → `runCoordinated`. It runs on the pool's `unitTasks` lane and never nests another unit.
- **unitClaim**: the `PIsland.unitClaim` AtomicBoolean. Only one holder at a time: a running unit, or Main/topology/save quiescing the island. Workers take it with `PIsland.tryClaimAutonomousWork`.
- **mainClaim / tryMainClaim** (`C/regions/IslandCommands.java`): Main takes one island's claim.
  - `mainClaim` spins and keeps pumping `drainMainChunkServices` / `drainRoutedBatch` while it waits. It is not reentrant.
  - `tryMainClaim` never waits. A false result owns nothing, and the caller must leave the body unentered.
  - Related: `mainHolds`, `mainRelease`, `mainClaimScoped`.
  - Distant pets ask the player's island for a shared `RegionScheduler.PetMiss` (at most one tick old, dropped when a block around the player changes: `petFloorMayChange`). `TamableAnimalMixin` skips only a proven impossible landing lookup, not the random draws. Otherwise `RegionScheduler.tryPetLanding` holds the source, tries the landing island without waiting, and re-keys a moved pet before releasing either. A busy or uncertain destination keeps the global fence.
- **Claim interest**: `PIsland.announceClaimInterest` / `withdrawClaimInterest` keep a waiter count. Units, chaining and the pacer yield on `PIsland.mainInterest()`.
- **Fence**: `IslandCommands.quiesceAllExcept(null[, budgetNanos])` takes every island's claim on every level. It is Main only, and `except` must be null. Release with `releaseAllExcept` / `releaseAllExceptAndPropagate`. Use `fenceWindowHeld` to detect nesting. Per-level variant: `RegionizedServer.quiesceAllIslands` / `releaseAllIslands` (topology, save).
- **Mod call** (`C/regions/IslandMainCall.java`): another mod's code runs inside an island tick (an event listener, a mixin) and calls something the island may not do: a teleport to another dimension, a respawn, a change of another island's entity or block, a command, a save. The coordinator parks at that call, Main runs the vanilla method under the all-island fence (`IslandCommands.routeModCall`), and the mod gets the real result or exception. Calls that follow each other closely share one fence (`Invocation.wantsLease`, the lease in `IslandCommands`). Where a mod looks at a slot of a distant player and then writes it, Main holds from the look on, because nothing may happen between the two (`IslandMainCall.look`, `C/regions/DistantItems.java`); only a write into a slot earns the next looks that hold. A thread that cannot park (a parallel helper, a shared read lease, a lock another thread waits for: `LockCircle.Watch`) leaves the call to Main after the tick and gets a stated fallback answer. A thread that the mod started itself waits for Main too when it changes a player (`IslandMainCall.besideMain`, `ForeignThreadHandoff`: one server task, at most 30 s). New hooks belong here, not in a fail-stop.
- **Mod work** (`C/regions/ForeignMainWork.java`): another mod's code runs on Main between Fabrolia's own steps: a tick listener, a task given to the server, the handler of its packet, a spawner, a ticking object. A *window* around it holds the claims of the islands it works on. Code that only reads never waits. The first change of a source (named by class, mixin handler, event or packet id) marks it; from then on its windows take the island of whatever they read or change, before the read, and code that runs every tick starts with the islands of its last places. What Main does while such code waits (`enterWait`: managed blocks, chunk services in a claim spin) is not its work.
- **Global lane**: `RegionizedServer.globalDomain`, i.e. gap and unpopulated regions. Main dispatches it once per level tick and waits only for this lane. Do not confuse it with the pool queues in `RegionWorkerPool` (`unitTasks`, `globalTasks`, `mainSafeTasks`, `mainOnlyTasks`; workers never poll `mainOnlyTasks`).
- **Clocks**:
  - **W** = world/day time: global and real-time anchored. Read with `IslandClock.wallTime` (`RawGameTime`).
  - **L** = island logical tick: `PIsland.logicalTick` / `EpochDomain.unitGameTime`. `PrimaryLevelDataMixin` serves it from `getGameTime()` via `IslandClock.gameTime()`: `contextTime()`, but one less while a player packet or a `#minecraft:tick` function of the unit head runs (vanilla does both before its clock moves; the loops of the timer queue come after that). Code that dates something in unit ticks there adds or subtracts `IslandClock.beforeTick()`.
  - A routed island body (command block, escalated function line, enchantment `run_function` body) runs on Main and keeps W for its world effects, which are converted into the clock of what they touch; only vanilla's once-per-tick command-block guard, `time query gametime` and `schedule` read the routing island's L, bound by `IslandClock.callWithRoutedOwnerTime` (`BaseCommandBlockMixin`, `TimeCommandMixin`, `ScheduleCommandMixin`). The binding also says that a body comes from ahead of its tick (a packet, a `#minecraft:tick` line; Main uses `IslandClock.callBeforeTick` for the functions of the entities it ticks): the conversions then count from the tick before (`IslandClock.delayBase`). The TimerQueue itself ticks in W; a per-tick root line that writes it keeps its root Main-resident (`FunctionPlanner`), so the line runs once per W tick as the queue's `(id, time)` dedupe assumes.
  - **G** = `server.getTickCount()`, for infrastructure only.
  - Main's game time bounds L (`C/regions/MainClock.java`, `IslandTickUnit.catchUp`;
    `-Dfabrolia.islandClock.main=false` restores the older wall-clock catch-up rule within
    1 s + 20 ticks): an island starts its
    unit of tick U only after Main published U (overworld `tickPending`, after the `#tick`
    functions), its deadlines lie on Main's tick grid, and a behind island runs its late units
    back to back toward Main's tick, never toward the wall clock; an island whose units are
    slower than Main's ticks stays behind. Two gaps end by a clock restart instead
    (`MainClock.restarts`, asked by the pacer before the gate): an island at least two ticks ahead
    (a finished local sprint), and one that is light again and further behind than vanilla's skip
    (1 s + 20 ticks, at most once in 10 s + 100 ticks). It runs no further unit; the next topology
    rebuild gives its cells a **new identity** on Main's clock (`PIsland.clockRestartWanted`, event
    `RESTART`), so every carry of an absorbed island moves its timers with their remaining delay.
    Never write L of a live island. The switch to async mode restarts every island the same way.
    The other direction: in a catch-up a due tick waits for
    the islands that keep Main's pace (`MainClock.keepsPace`: driven by the pacer, not paced slower
    than Main, and one of the last two units below a period, `PIsland.paceCostNanos`) to finish the
    previous one (`MainClock.awaitsIslands`), so vanilla's catch-up after a stall below its 2 s skip
    does not run ahead of the islands. The bound (`MainClock.leadBound`, noted as `tickServer`
    starts) is the due time for a tick that started less than a period late, so on schedule Main
    never waits; in a catch-up one period, kept on the grid of the previous bound so the lateness
    does not grow. After a tick that published nothing (the empty-server pause) Main does not wait.
    While no unit of it is in flight (`MainClock.skipsHeldByMain`), Main does not wait for an island
    held for its pending topology rebuild (`MainClock.heldForRebuild`, recorded in the unit's HOLD
    commit and its receipt; the rebuild's commit pulls that island's retry forward,
    `TemporalControl.Pacer.rebuildCommitted`), nor for one whose next unit yields to the
    entity-status claim (`statusClaimWanted`, dropped only by the entity-status drain of Main's
    level tick); a unit already in flight is waited for. The landing sync takes an idle
    rebuild-held island as blocked. Calls nested in the wait (a post-tick boundary pass, a task
    vanilla's loop runs) are booked apart (`mainClockLeadNestedUs`, longest pass
    `mainClockLeadServiceMaxUs`, longest gap `mainClockLeadGapMaxUs`); a wait that passed its bound
    inside one counts as ended at the bound only if an island still trails, and apart
    (`mainClockLeadNestedBounds`). The publish first hands the island block events
    queued in the levels' shared sets to their islands (`IslandBlockEvents.handOffAtPublish`)
    and folds the block-entity tickers Main registered into the island cell index
    (`IslandBlockEntityTicks.foldAtPublish`): Main's `runBlockEvents` slot and its entity-phase
    fold both come after the publish.
  - Players of an island tick L after the routed commands of L that can observe a player, and those
    commands of L+1 run after the players' tick L (`C/regions/PlayerTickOrder.java`,
    `C/regions/PlayerObservation.java`: a capped park before the entity phase of an island with
    players, a Main-side deferral of observing routed bodies, a bounded wait at Main's `#tick` head and
    connection tick, arrival marks at Main's publish; `-Dfabrolia.d12.playerOrder=false` switches it
    off). A command-block run marks its island an observer when its command or its chain's can observe
    a player (`PlayerTickOrder.commandBlockScan`). An A5 handoff that owes the player's tick of T (a
    routed `tp` or `kill`, or an island's cut turn for a Main-only packet) lands before Main's
    connection tick of T (`AsyncIslandPlayerTicks.landBeforeConnections`); for routed moves Main's
    connection tick first waits for the islands whose commands can move a player. A listener tick that
    Main's connection tick leaves to the player's island (also to an island that is only about to admit
    the player, `d12VenueListenerSkips`), or skips for a player in a Main handoff, is
    queued behind that player's Main entity tick of the same tick (now, or once the island or the
    handoff queues it); the landing after Main's tick waits (bounded) until each such turn has run or
    been queued, and runs a handoff such a turn waits behind instead of leaving it to the task queue.
    A turn still open when that wait ends stays armed: it runs late behind the player's Main entity
    tick of that tick once one is queued, or counts as dropped when the island's unit of the tick ended
    without either (`d12SkipLateIslandRan`, `d12SkipLateRecovered`, `d12SkipLost`).
    When Main has already run that player's entity tick of the tick (the island refused to admit the
    player and queued its entity tick on Main, which Main's ingress drain ran before the connection
    tick), no later entity tick would carry a skip: Main runs the listener tick itself, right after it
    (`d12VenueMainBodyListeners`, `d12CutMainBodyListeners`).
    A connection has one listener tick per tick, whoever runs it. An island that cuts a turn after
    Main's connection tick left it the listener tick hands Main both halves (without the entity tick
    if the player's new vehicle has ticked the player since). A rider that leaves its vehicle in the
    entity tick Main ran gets the listener tick at the landing, unless the island's pass came to the
    player behind the vehicle. An island leaves out a listener tick that Main's connection tick ran
    before the island admitted the player (`mainRanListenerAheadLocked`), and after a respawn the new
    player starts with the tick after the old player's last listener tick (`noteRespawn`).
    A player or an entity that comes to an island a little behind (a teleport, a mount, a flight across
    the border) has had some of its next ticks already; the island leaves them out
    (`hasHadTheUnitsTickLocked`, `RegionKeyed.hasHadTick`). From `MainClock.OVERLOAD_LAG` ticks on it
    does not: a player would stand still for as long as the island is behind.
    The disconnect tick: vanilla's connection loop drops a closed connection
    before its listener tick, and `Connection.tick` drops one that closed during it, so a leaving
    player keeps its entity tick of that tick and loses the listener tick. A listener tick that runs
    outside that loop (an island's late half) makes both checks around it; a channel still open after
    it counts as open for the loop of that tick (`ServerConnectionListenerMixin`), so a close in
    between is handled in the next tick. One that comes after the loop of its tick found the channel
    open runs once even if the channel closed since (vanilla ran it in the loop). Before its loop, Main waits (bounded, as above) until the
    island of a player whose channel closed finished the tick
    (`AsyncIslandPlayerTicks.awaitClosedPlayerTurns`). `-Dfabrolia.d12.closedListener=false` switches
    it off (counters `d12ClosedListener*`, `d12ClosedTurn*`).
    Main's waits for the claims of several islands (the per-level quiesce, the bucket drain) withdraw
    their claim intents while an island is parked for observers that have not routed their commands
    yet, and run those commands until the park ended.
  - Rates and the pacer live in `C/regions/TemporalControl.java` (`Pacer`, `ensurePaced`). Rates never touch clocks.
  - **Naming trap:** in fail-stop comments, "W" means the winning fatal Throwable, not the world clock.

## 6. Tick walkthrough

### One Main tick (physical Main)
1. Server loop: `C/mixin/server/MinecraftServerMixin.java`.
   - `pollTask` HEAD → `RegionScheduler.throwWorkerFailureIfAny`.
   - After `tickServer`: `MainClock.noteTickEnd` (`OwedLight.sweep`: no island that stands still keeps light changes back), then `RegionScheduler.drainDeferredLifecycleTransitionsAtPostTickBoundary`.
   - `processPacketsAndTick` start → `MainClock.notePackets` (the packets belong to the tick right behind them); `tickServer` start → `MainClock.noteTickStart` (the lead wait's bound).
   - Vanilla's wait for the next tick (`fabrolia$markExactTopLevelManagedBlock`), once the tick is due:
     first `MainClock.awaitsIslands` (the islands that keep Main's pace finish its tick, at most
     until `MainClock.leadBound`), then `NetherPortalTransfers.holdsNextTick` keeps the next
     tick from starting while an accepted Nether cohort is queued and also runs
     `rebuildPendingTopologyWhileHeld`. Both repeat the post-tick boundary services meanwhile
     (`RegionScheduler.repeatPostTickBoundary`; a repetition is no tick:
     `repeatingPostTickBoundary`) and park 100 µs between polls as vanilla's managed stalls do
     (`fabrolia$wakeAtDeferralBound`; see the Nether row in §7). Then Main ends the crossings
     of players that still wait for its part (`NetherPortalPlayerAccess.finishCrossings`):
     the islands are idle here, right behind Main's tick they mostly are not.
2. `tickChildren` is wrapped by `MinecraftServerMixin.fabrolia$regionalPlayerServerPhase`.
   - V2 on: `RegionalPlayerEntityTicksV2.beginServerTick` → body → `RegionScheduler.commitSuccessIfHealthy` → `finishServerTick` / `abortServerTick`.
   - V2 off: `commitSuccessIfHealthy(() -> {})` before and after the body; no permit is held across it.
   - Connection tick: `throwWorkerFailureIfAny` → `RegionalPlayerEntityTicksV2.beforeConnections` → `ConsoleCommandFenceScope.runDedicatedTickConnection`.
   - Function tick: `ServerFunctionManagerMixin.fabrolia$markTickTag` → `AdvancementBuffer.beginTickHeadWindow` → `IslandFunctionHead.publishTickRoots`. The tick head takes the global fence for the rewards of triggers that repeat every tick (`AdvancementBuffer.Repeating`). A console, RCON or player command, a tick function and a scheduled function first apply what the islands left to Main (`IslandCommands.settleHandedOver`: the end of players' Nether crossings, `mainOnlyTasks`, `mainSafeTasks` and the advancement FIFO), because in vanilla it happened inside the tick before them. A command block that Main runs for its island does the same under the fence of the routed batch, but only with what the islands left before its own tick (`HandedOver`, `IslandCommands.settleBefore`): the entities of a tick follow its command blocks. Crossings end before every routed command: their players already stand at the exit. All console commands of one tick share one fence (`IslandCommands.consoleCommandsUnderOneFence`): in vanilla nothing ticks between two of them.
3. Per `ServerLevel.tick`:
   1. HEAD, `C/mixin/world/ServerLevelNearestPlayerMixin.java` `fabrolia$rebuildPlayerIndex`, in this order:
      - `PlayerChunkIndex.rebuild`
      - `VmpTrackerIndexApply.scheduleFor`
      - `RegionizedServer.onLevelTickStart` (flips the async latch, `globalDomain.epoch++`)
      - `evictIdleRegions`
      - `rebuildIslandsIfDirty`
      - In async mode: `IslandCommands.drainRoutedBatch`, then `RegionScheduler.drainMainSyncOutOfPhase`.
   2. Vanilla sub-phases. Each one is wrapped in `runSuccessBodyIfHealthy` (`C/mixin/world/ServerLevelMixin.java`). Main does only the global/ownerless part of each:
      - scheduled ticks: `fabrolia$islandScheduledTicks` → `IslandScheduledTicks.slotPartitionedAsync` (async islands; otherwise the vanilla scheduler runs)
      - raids: `RaidsTickMixin.fabrolia$dispatchRaidLifecycle` → `RaidIslandDispatch.dispatch`
      - chunk source tick
      - block events: `fabrolia$islandBlockEvents` → `IslandBlockEvents.runPartitioned`
   3. Entity phase: `ServerLevelMixin.overwriteEntityTicking`.
      1. `ServerChunkCacheMixin.fabrolia$armDeferredChunkWork` (arms the global-lane spawn and random ticks).
      2. `RegionScheduler.dispatchPreEntityWork`, which reaches `RegionizedServer.dispatchPreEntityWork()`:
         - `CrossDimArrivals.publishGlobal`, `TpsHud.tick`
         - async only: `TemporalControl.tickAcks`, `CrossDimLinks.mainTick`, `ChunkDelivery.liveness`, `IslandBlockEntityTicks.preUnitMaintenance`
         - per island: `IslandTickUnit.submitUnit` (sprint/coherent-behind islands) or `TemporalControl.ensurePaced` (normal islands, which the pacer drives)
         - global lane: `ThreadedRegionizer.snapshotAtEntityDispatchCut` → `RegionizedServer.dispatchEntityPhase(globalDomain, …)` (queues only)
      3. `ParallelProcessor.pumpUntilDone`: helps with `drainReadyMainSyncTicks`, `drainReadyMainTracking` and region tasks. It never drains `MinecraftServer.pollTask`.
      4. Drain the accepted Main-sync work, then `RegionizedServer.tickGlobalEntitiesInVanillaOrder(consumer)` visits the global remainder of a finite linked-list snapshot (skipped when no global-domain region indexes an entity, the normal async state).
      5. Then:
         - `RegionizedServer.drainDeferredCrossRegion`
         - `drainOverdueMainSyncTicks` / `drainOverdueMainTracking` (`RegionScheduler.IslandBuckets`, `MainSyncService`)
         - `ParallelProcessor.onEntityTickBatchEnd` → `AdvancementBuffer.applyDeferred`
   4. Block entities: `LevelMixin` → `IslandBlockEntityTicks.tickPartitioned` (global part only). Then entity-section tick and broadcast (`ServerChunkCacheMixin.fabrolia$losslessGlobalBlockUpdateDrain` → `GlobalBlockUpdateDrain.drainLevel`).
4. Autosave and `save-all`:
   - `MinecraftServerMixin.fabrolia$quiesceIslandsForServerSave`: `quiesceAllExcept(null)` → `SaveDurability.callDeferred` → `releaseAllExceptAndPropagate`. With flush it also calls `AsyncSaveWriter.awaitAll`.
   - `PlayerListMixin.fabrolia$deferPlayerFileWrites` → `IslandSaveGroup`.

### One island unit (`IslandTickUnit.runCoordinated`, on a region worker)
Admission:
- `NetherPortalTransfers.beforeUnitAdmission`
- claim via `PIsland.tryClaimAutonomousWork`. The unit yields with no body run if `mainInterest()` is set or a Main fence is active.
- freshness check (`IslandUnitAdmission`).

Body (L = `logicalTick + 1` is written into `d.unitGameTime`):
1. `IslandScheduledTicks.preflightIslandScheduled`. A false result is a HOLD, and the body is skipped.
2. `IslandBlockEvents.beginUnitCapture`
3. Unit head:
   1. `CommandShards.serviceIslandTasks`
   2. `CrossDimArrivals.publishIsland`
   3. `AsyncIslandPlayerTicks.replayHeadPackets`: the queued packets of the island's players, in their order of arrival over all of them. This is vanilla's packet phase: the old game time, `handlingTick` false, and everything a packet starts (a thrown item, a block event, a scheduled tick) takes part in this unit.
   4. `IslandFunctionHead.runIslandHead` (datapack `#tick` roots). Gated by `ScheduledTickIslandAdmission.shouldApplyUnitHead`.
4. Scheduled ticks: `IslandScheduledTicks.runIslandScheduled` (false → HOLD).
5. Raids: `RaidIslandDispatch.service`.
6. Chunk pass: `ServerChunkCacheMixin.fabrolia$tickIslandChunks` (spawning, thunder, random ticks). With 128 or more chunks to spawn in, idle workers first run every spawn attempt up to vanilla's last test (`SpawnProbe`); the coordinator repeats only those that got that far, with the same random numbers.
7. Block-update flush: `ServerChunkCacheMixin.fabrolia$flushIslandBlockUpdates`. This is vanilla's `broadcastChangedChunks` slot (end of the chunk-source tick, before block events). It sends the previous unit's event, entity and block-entity changes together with this unit's head, scheduled-tick, raid and chunk-pass changes, so a piston's blocks reach clients one island tick after its block-event packet. Do not move it to the unit tail: clients simulate pistons from the event packet, and the final block arriving in the same tick cuts their push short.
8. Block events: `IslandBlockEvents.runIslandEvents`, then `endUnitCapture`.
9. Membership cut: `epoch++` under `ThreadedRegionizer.lockDomainCreationCut`.
10. Entity phase. `RegionizedServer.dispatchEntityPhase(d, members)` drains member queues only. The coordinator waits in `IslandTickUnit.awaitEntityBarrier` (`EntityBarrierWatchdog`); a movable unit (no global sprint, no copper container window that binds extra claims to its thread) may instead suspend at the barrier (`IslandTickUnit.suspendAtBarrier`) and yield its worker without giving up its claim, and its tail resumes on any worker (`resumeAfterBarrier`, `RegionWorkerPool.RetainedUnit`). After the exact join, `tickIslandEntitiesInVanillaOrder` takes a finite cut of `EntityTickList` and visits it in insertion order: `collectIslandCut` reads the island's own regions' entity indexes and sorts their listed members by the number `EntityTickListMixin` stamps on each insertion (`TickListMember`), instead of copying and walking the whole level list once per island. `IslandEntityPhaseScope` checks the join and claim. `FabroliaConfig.islandEntityParallel` (default `true`; `/fabrolia regions islandentities vanilla|parallel`) permits parallel calculations on captured inputs, never concurrent entity bodies. A tree carrying a Main-owned player keeps its position in the pass via `IslandCommands.routeEntityOrdinal`. A final TNT tick whose blast or movement leaves its owned footprint uses an all-island Main fence.
11. `RegionizedServer.drainDeferredOps` (deferred cross-region replay)
12. Block entities: `IslandBlockEntityTicks.tickIslandCells`
13. Tracking flush: `IslandEntityTracking.flush`
14. Player late turn: `AsyncIslandPlayerTicks.runLate` (also `sendPredictedBlockCorrections`)
15. `ChunkDelivery.sealPending`

Tail:
- `OwedLight.handOver`: the light engine hears of the unit's block changes only now, and of those Main made in the island's chunks ahead of this unit. As in vanilla, light changes between two ticks. The engine must hear of the changes of one chunk in their order (one queue entry per chunk), and whoever saves, sends or forgets a chunk's light calls `OwedLight.tellOfChunk` first (`ChunkMapMixin`, `ThreadedLevelLightEngineMixin`, `FabroliaC2meChunkTeardownMixin`). The engine must also see the chunk: vanilla's finds one that is out of sight until its unload has run (`ServerChunkCacheMixin.fabrolia$lightUntilTheUnload`). ScalableLux without C2ME listens on Main only and drops what it hears of a chunk out of sight: it gets the changes through `IslandRegistry.lightForMain`, and an unloading chunk comes back for them (`OwedLight.tellOfUnloading`).
- `prepareCompletion` and `CrossDimArrivals.prepareSeal`, then `RegionScheduler.commitSuccessIfHealthy` (`AttemptOutcome.ADVANCED`; L++).
- On HOLD, the tail commits without advancing L.
- Invariant: **L moves only through the unit's successful completion.**
- The early player half `AsyncIslandPlayerTicks.tryRunEarly` runs inside the entity phase, from `RegionizedServer.tickOneAdmitted`. It also replays the packets that the head cut but left queued: those Main has to run, and those of a player in its first unit on the island.

## 7. Subsystem table

| Subsystem | Key files | Entry points | Invariant | Tests |
|---|---|---|---|---|
| Scheduler / worker pool | `C/regions/RegionScheduler.java`, `RegionWorkerPool.java`, `RegionWorkerThread.java`, `C/ParallelProcessor.java` | `RegionScheduler.start`, `RegionWorkerPool.workerLoop`, `workOnceBody`, `enqueueUnit`, `ParallelProcessor.pumpUntilDone` | Lock order: scheduler `LIFECYCLE_LOCK` → pool monitor. Never join workers while holding it. | `RegionWorkerPool*Test` (Lifecycle, MainOnlyLane, PlayerLane, CausalSuccessBody, RetainedShutdown, ShutdownActivityEpoch), `RegionScheduler*Test`, `QueuedMainTaskFailStopTest` |
| Regionizer / topology / rebuild | `ThreadedRegionizer.java`, `RegionizedServer.java`, `IslandRegistry.java`, `RegionGrid.java`, `TrackerTopologySnapshot.java` | `RegionScheduler.onChunkFullChange` → `RegionizedServer.onChunkFullTransition`; `rebuildIslandsIfDirty` → `rebuildIslandsBody` → `IslandRegistry.applyRebuild`; `evictIdleRegions` | The rebuild runs under `quiesceAllIslands`. The registry is mutated only on Main at the level-tick head. Lazy drift (`LAZY_TOPOLOGY_TICKS`). | `RegionPopulationTopologyTest`, `TopologyRegionCreationGateTest`, `LazyTopologyAndAsyncEvictionTest`, `RegionCreationEpochBaselineTest`, `RegionGridTest`, `RegionDoneSealRaceTest` |
| Temporal control / pacer | `TemporalControl.java`, `MainClock.java`, `IslandClock.java`, `RawGameTime.java`, `IslandUnitAdmission.java` | `TemporalControl.ensurePaced`, `Pacer.fire`, `Pacer.reconcile`, `onTopologyCommitted`; `/tick rate\|sprint island here` | "Rates never touch clocks or deadlines". Main never submits an ordinary unit directly. | `AutonomousPacerTicketStateTest`, `AutonomousPacerNormalStopTest`, `IslandSprintPreparationPauseTest`, `TemporalSessionPruneTest`, `IslandClockHandlingPhaseTest`, `IslandUnitAdmissionTest` |
| Entity ticking & dispatch | `RegionizedServer.java` (`dispatchEntityPhase`, `tickIslandEntitiesInVanillaOrder`, `tickGlobalEntitiesInVanillaOrder`), `IslandEntityPhaseScope.java`, `EntityTickListSnapshotAccess.java`, `TickListMember.java`, `TntExplosionFootprint.java`, `EntityTickLease.java`, `EntityBarrierWatchdog.java`, `ColorGate.java`, `C/mixin/entity/EntityTickListMixin.java`, `C/mixin/entity/EntityMixin.java` | `ServerLevelMixin.overwriteEntityTicking`, `fabrolia$guardTickNonPassenger`, `fabrolia$guardTickPassenger` → `RegionScheduler.deferForeignPlayerPassenger`, `EntityTickLease.tryBegin` | Dispatch requires an exact region-creation cut. Both calculation modes use the ordered pass in §6. Include births before the snapshot; defer births during traversal. Async mode requires `FabroliaConfig.regionEventScheduler`. | `EntityPhaseMembershipParityTest`, `IslandEntityPhaseScopeTest`, `TickListMemberTest`, `IslandEntityPhaseModeTest`, `MinecartCollisionOrderTest`, `EntityTickLeaseTest`, `IslandBarrierWatchdogTest`, `IslandEntityBarrierWaitTest`, `EntityDispatchModeLifetimeTest`, `EntityUnloadStarvationAdmissionTest`, `OwnChunkFullGateTest`, `ForeignPlayerPassengerDeferralTest` |
| Entity tracking | `IslandEntityTracking.java`, `TrackingViewerPass.java`, `TrackerIndexChanges.java`, `TrackingPublicationBinding.java`, `TrackingTopologyAdmissionGate.java`, `VmpTrackerIndexApply.java`, `C/mixin/vmp/NearbyEntityTrackingMixin.java`, `C/mixin/server/ChunkMapTrackedEntityMixin.java`, `ServerEntityIslandTrackingMixin.java` | `IslandEntityTracking.flush` (unit tail), `route`, `beginMainPublication` / `finishMainPublication`; `NearbyEntityTrackingMixin.fabrolia$tickTrackers` | Every pairing mutation is staged and then committed by its owner, under the `TrackedEntity` monitor. A new entity's first pairing commits at the end of `ChunkMap.addEntity` when the adding thread owns its island (`pairAtOnce`), so packets about it later in the same tick find a client that knows it; otherwise at the owner's tail. The tracker binds itself to its `ServerEntity` (`ServerEntityTrackerAccess`): a mod may wrap the synchronizer, so that object never stands for the tracker. Non-player add/remove never takes the tracker lock. An island-owned tracker in entity-ticking range publishes once per tick at its unit tail, watched or not (vanilla's `sendEntityChanges` publishes every such tracker); Main's pass skips it (`ownerPublishesForMainPass`, asked before vanilla's range read without the tracker monitor: it reads the owner field before the state, which only goes from ACTIVE to RETIRED). The owner field names only an island whose cadence set holds the tracker: only `attachCadence` and `detach` write it, under the monitor and together with the set. A publication admits the cadence body only for an entity with a persistent Main publisher, and the pairing commit only with staged membership: either body returns without effect otherwise. Inside a commit VMP's `vmp$tickAlways` is skipped (`FabroliaVmpPairingRefreshMixin`). Under `/tick freeze` (units run no body) Main runs each island's flush under its claim right before vanilla's pass (`RegionizedServer.publishFrozenIslandTracking`). | `IslandEntityTrackingWiringTest`, `FabroliaIslandOwnershipTest`, `ServerEntityTrackerBindingTest`, `FrozenServerWiringTest`, `TrackedEntityPendingPairingTest`, `IslandEntityPairingStateModelTest`, `TrackerIndexChangesTest`, `TrackingPublicationBindingTest`, `TrackingTopologyAdmissionGateTest`, `T/mixin/vmp/VmpPlayerTrackingLockWiringTest` |
| Players: A5 player ticks | `AsyncIslandPlayerTicks.java`, `IslandPlayerTurnSession.java`, `PlayerTurnOwnership.java`, `AsyncIslandPlayerLifecycle.java`, `RegionalPlayerEntityTicksV2.java`, `PlayerRemoteState.java` | `AsyncIslandPlayerTicks.replayHeadPackets`, `tryRunEarly` / `runLate`, `runMainListenerTick`, `enqueueRoutedMutation`; `RegionalPlayerEntityTicksV2.setEnabled` (runtime gate) | One venue owns a player at a time (`PlayerTurnOwnership.currentThreadOwns`). Once an island body has started, it is never retried on Main. Each packet of the unit head is a turn of its own that ends in `completePacketTurn` and leaves the tick's body to come; one that hands the player to Main (a death, a mount) hands that body over with it, and the entity phase then adds none (`accountsFor`). A lifecycle mutation between a player's early and late half (a routed body on fenced Main, or another body of the unit) keeps the listener tick on the island when the player is still live there; otherwise the island closes the turn without a body and the tick joins the listener's ordered Main ingress (`handOwedListenerTickToMain`: it runs after the handoff, later than the island's late slot). While the server is frozen (`/tick freeze`, steps included) no player is eligible: Main takes the players islands own at the head of each frozen tick (`RegionalPlayerEntityTicksV2.handOffPlayersWhileFrozen`, the gate's quiesced clear) and ticks them and what carries one in its pass over the frozen level's whole entity list (`RegionizedServer.tickWhileFrozen`), as vanilla does. A player whose open menu or block break still points into another island (after a same-level teleport) gets no island venue; its Main tick, listener tick and menu packets run under the global fence (`PlayerRemoteState`). | `IslandPlayerTurnSessionTest`, `HeadPacketReplayTest`, `FrozenServerWiringTest`, `PlayerRemoteStateTest`, `PlayerRemoteStateWiringTest`, `IslandPlayerTurnSessionConcurrencyTest`, `PlayerTurnOwnershipTest`, `PlayerTickV2WiringTest`, `RegionalPlayerTickWiringTest`, `AsyncIslandPendingDisconnectTest` |
| Players: packets / connection outbox | `AsyncIslandPacketPolicy.java`, `IslandBlockUse.java`, `AsyncIslandPacketContinuations.java`, `ConnectionOutbox.java`, `C/mixin/network/ConnectionIslandPlayerMixin.java`, `PacketProcessorPlayerTickMixin.java` | `ConnectionIslandPlayerMixin.fabrolia$enqueueIslandPlayerPacket` → `AsyncIslandPlayerTicks.enqueuePacket` → `AsyncIslandPacketPolicy.classify` (`ISLAND_FIFO` / `MAIN_FIFO`); S2C via `ConnectionOutbox.offer` | Exact-class allow-list (`AUDITED_26_3`): unknown/mod packets fall back to `MAIN_FIFO`. A packet targeting another player, a remote hook or menu, or a step out of the island waits with its suffix for the entity phase and goes to fenced Main before its body starts (`requiresMainInteraction`). Block use checks the stack and site only inside the reserved turn, and enters the Main lane while another mod listens to it (`ForeignMainWork.listensToBlockUse`). A refusal hands the unentered packet, suffix and tick to Main with the usual block-use claim. Each connection's packets go out in exactly the order they were appended. | `AsyncIslandPacketPolicyTest`, `IslandBlockUseTest`, `VanillaPacketHandlerCoverageTest`, `PacketLaneProductionPathTest`, `ConnectionOutboxTest`, `PacketFailureContainmentTest`, `A5ShutdownIngressTest`, `AsyncIslandPacketContinuationWiringTest` |
| Players: chunk delivery | `ChunkDelivery.java`, `ChunkDeliveryCandidates.java`, `ChunkBatchAckReplay.java`, `FabroliaFullChunkPublisher.java`, `FabroliaDeliveryListener.java`, `C/mixin/server/FabroliaPlayerChunkSenderMixin.java`, `FabroliaChunkAckMixin.java`, `PlayerMapMixin.java`; for the code of the loader and mods in vanilla's sender `ChunkSendHooks.java` (is there any?), `VanillaChunkSends.java`, `ChunkSendBody.java` | `ChunkDelivery.beginTrackingLevel` (Main, opens the listener's session), `track`, `sealPending` (unit), `sendNextChunks`; `VanillaChunkSends.follow` / `sendBatch` (Main), `onAck`, `quit` / `leaveForConfiguration` / `retireAllForServerStop` | Chunk data is captured only by its owner. The sender/Main never waits for an island claim and never spins: for the code of mods `VanillaChunkSends` takes the claims that are free (`tryMainClaim`), and after a second it asks for one fenced turn. One session per play listener, opened on physical Main by its ChunkMap membership or by a mark on Main that comes before it (Carpet's shadow moves the new player inside `placeNewPlayer`); retirement sets the listener's tombstone, so a late callback never recreates it, and a mark without a session off Main fails loud. | `ChunkDeliveryCandidatesTest`, `ChunkDeliveryPublicationProgressTest`, `ChunkDeliveryLifecycleWiringTest`, `ChunkDeliverySuccessLinearizationWiringTest`, `ChunkBatchAckOwnershipTest`, `ChunkWriteEnqueueFenceTest` |
| Chunk pass & spawning (census) | `C/mixin/server/ServerChunkCacheMixin.java`, `NaturalSpawnChunks.java`, `SpawnProbe.java`, `SpawnCapLanes.java`, `C/parallelised/utils/SpawnCensus.java`, `SpawnIndex.java`, `ParallelSpawnHelper.java`, `LocalCapPackReservation.java`, `C/mixin/entity/spawn/NaturalSpawnerMixin.java`, `C/utils/RandomTickSequence.java` (every worker draws the positions of random ticks from its own `Level.randValue`) | `fabrolia$tickIslandChunks` (island); `fabrolia$armDeferredChunkWork` / `fabrolia$interceptTickSpawning` (Main); `ParallelSpawnHelper.censusIslandLane`, `buildState` | Per-lane candidate sets partition vanilla's set exactly. Both censuses count the mobs of full chunks, with C2ME only of those with a simulation level (`ParallelSpawnHelper.censusChunks`). A lane checks the cap against the SUM of all lane slots and never waits. A probed attempt only reads; code of an unknown mod in the attempt (a mixin, a NeoForge spawn event) keeps the pass on one thread (`SpawnProbe.Hooks`, `MinecraftPlatform.hooksSpawnAttempts`). | `NaturalSpawnChunksTest`, `SpawnCapLanesTest`, `T/parallelised/utils/SpawnCensusQueryAcceptanceTest`, `SpawnIndexStrikeLifecycleTest`, `LocalCapPackReservationTest`, `T/mixin/entity/spawn/SpawnLocalCapReservationPinTest` |
| Scheduled ticks / tick domains | `IslandScheduledTicks.java`, `TickDomains.java`, `TickStripes.java`, `FabroliaTickDomain.java`, `CausalScheduledTickIndex.java`, `ScheduledTickIslandAdmission.java`, `C/mixin/world/LevelTicksMixin.java`, `LevelChunkTicksMixin.java` | `preflightIslandScheduled`, `runIslandScheduled`, `slotPartitionedAsync`; `TickDomains.rebaseTo`, `resolveNow` | Every trigger time in a container is in the clock domain its tag names. The lane lock is striped by region cell (`TickStripes`, 1024 per lane): a single-chunk site takes its chunk's stripe, the island commit/collect takes the sorted stripes of its prepared chunks, clear/copy and the handler-failure restore take all. Order: visibility → block-lane stripes ascending → fluid-lane stripes ascending → slice state → container monitor; an out-of-order acquisition throws. A chunk below its scheduled-tick stamp (`NewlyTickingChunks.schedTicksAt`) is vanilla's per-container refusal, never a HOLD. A refused redstone pulse holds its island only while its chunk can still become ready, all chunks together for at most `HOLD_LIMIT_NANOS`, and never in a global sprint or step frame. | `ScheduledTickIslandAdmissionTest`, `ScheduledTickHoldTest`, `ScheduledTickClockDomainTest`, `ScheduledTickSliceRegistryTest`, `TickDomainsProductionPathTest`, `TickSaveRaceTest`, `IslandScheduledHoldStreakTest`, `TickInspectorProductionPathTest`, `TickStripesTest` |
| Block entities | `IslandBlockEntityTicks.java`, `BlockEntityTickerList.java`, `BlockEntityTickerPositionIndex.java`, `BlockEntitySleepDomains.java`, `BlockEntityIndexRetention.java`, `HopperClockHeal.java`, `C/mixin/world/LevelMixin.java` | `tickIslandCells` (unit), `tickPartitioned` (Main), `registerTicker`, `preUnitMaintenance` | Cell membership is fixed at registration time. Never hold the `BlockEntityTickerAccess` monitor while running ticker bodies. | `IslandBlockEntityFailStopTest`, `BlockEntityTickerListTest`, `BlockEntityTickerPositionIndexTest`, `BlockEntityIndexRetentionTest`, `BlockEntityRegistrationRaceTest`, `T/mixin/lithium/HopperSleepClockDomainTest` |
| Block events | `IslandBlockEvents.java`, `BlockEventQueueAccess.java` | `runIslandEvents`, `runPartitioned`, `captureLocal` (`ServerLevelMixin.overwriteQueueAdd`) | Island events run before its entity phase. A canonical pending-identity set spans shared, active and captured queues. Dequeue removes one identity immediately before its callback; cancellation reaches all stores. | `BlockEventPendingParityTest` |
| Chunks that start to tick | `ChunkPostProcessing.java`, `NewlyTickingChunks.java`, `C/mixin/world/LevelChunkMixin.java` | `LevelChunkMixin.fabrolia$postProcessWithTheIsland` → `ChunkPostProcessing.run`; `NewlyTickingChunks.entered`, `ticksAt`, `schedTicksAt` | What the generation left over (first fluid flow, neighbour shapes, block entities) changes the chunk and the edge of its neighbours, so Main does it under the claim of the chunk's island. It only tries for the claim; if the island is in a tick, the work follows in the tracking lane and tells the clients itself. | `ChunkPostProcessingTest`, `NewlyTickingChunksTest` |
| Block updates / broadcast | `GlobalBlockUpdateDrain.java`, `IslandBlockUpdateAccess.java`, `MainPacketBlockCorrections.java`, `ServerChunkCacheMixin.java`, `C/mixin/world/ChunkHolderMixin.java` | `fabrolia$queueIslandBlockUpdate`, `fabrolia$flushIslandBlockUpdates`, `GlobalBlockUpdateDrain.drainLevel`; `AsyncIslandPlayerTicks.sendPredictedBlockCorrections` | An island publishes its holders at its own chunk slot (before its block events), one island tick after the changes of its event, entity and block-entity phases. Main may publish an island's holder only while it holds that island's claim, and takes a claim for that only when the island is not publishing (frozen server, or `PIsland.blockUpdateSlotNanos` older than two island periods: no unit yet, HOLD, fence); otherwise it hands the holder over. A packet body Main runs under the island's claim (`MainPacketBlockCorrections.run`) publishes only the dirty marks it introduced, to their watchers and the actor, before its ACK; marks of an island Main releases in the middle of the body go out before that release (`beforeRelease`). Deliberate deviation: a block changed by a player's packet on the island reaches other watchers at most one island tick later than in vanilla; the actor gets `sendPredictedBlockCorrections` (island replay) before its ACK. | `GlobalBlockUpdateDrainTest`, `MainPacketBlockCorrectionsTest`, `IslandBlockPublicationWiringTest`, `IslandBlockPublicationRaceModelTest`, `PredictedBlockCorrectionModelTest`, `PredictedBlockCorrectionWiringTest` |
| Nether portals & cross-dim | `NetherPortalTransfers.java`, `NetherSourceCohorts.java`, `NetherPortalPreparation.java`, `NetherPortalPlayerAccess.java`, `CrossDimArrivals.java`, `CrossDimLinks.java`, `EndPlatformHandoff.java`, `C/mixin/utils/EntityHandlePortalMixin.java`, `C/mixin/world/CrossDimTeleportMixin.java`, `C/parallelised/utils/PlayerDimensionTransition.java` | `EntityHandlePortalMixin.fabrolia$handlePortal` → `NetherPortalTransfers.submit`, `serviceOne`, `serviceMain`; `CrossDimTeleportMixin.fabrolia$stageArrival` → `CrossDimArrivals.stage` / `publishIsland` / `publishGlobal` | Main inserts an arrival at once where it holds the destination (a command, `CrossDimArrivals.mainInsertsAtOnce`); what it stages elsewhere leaves with its level's entity batch or, at the latest, at the post-tick boundary (`sealAtPostTickBoundary`: an idle End runs no batch). A Nether request leaves its source tick as data, never as a Main teleport. Vanilla copies the entity in the middle of that tick (`Entity.handlePortal`), here the copy is made after it, so the rest of the tick must not change what the copy gets: position, motion and rotation are captured (`NetherPortalTransfers.Position`), the leash, fire, effects, air, the life of a vex and the delay of a spawner cart stand still (`EntityMixin`, `LivingEntityMixin`, `*PortalReservationMixin`), because the entity counts as removed and takes no damage then. Other timers are one tick on. While it waits, a teleport by a command or a mod and `/kill` cancel it (`EntityMixin.fabrolia$teleport`, `KillCommandMixin`); any other kill or discard does nothing. What a cancelled crossing leaves in the portal gets back its cooldown from before (`Transfer.restoreCooldown`), as does what is saved while it waits: vanilla renews a cooldown for as long as the entity touches the portal, so with the crossing's own a cart at rest there would never cross. Its body adds the arrivals to the destination islands directly, under their claims, and only once they ran the tick vanilla runs before the teleport (`NetherPortalTransfers.destinationRunsThrough`: source tick S into a level vanilla ticks earlier, Nether to Overworld, and for a player, whose `doTick` vanilla runs after every level; else S - 1, only a lower bound: the destination island's unit S can run before the body, so Overworld to Nether first ticks one tick later than vanilla (measured: a minecart crosses in 2 ticks, vanilla 1; harness canary `portal_ow`); capped at Main's tick; checked before and under the claims; at most one Main tick period from the first refused attempt, then the body lands as before, counted as `netherDueWaitBounds`; as Main's lead wait, only for an island that keeps Main's pace (`MainClock.keepsPace`: not frozen, stepped or sprinting, not paced slower than Main, one of its last two units below a period), but also for one held for Main's pending rebuild, which the held tick runs and whose commit pulls the island's retry forward; Main's compatibility and quiescent drains do not wait, no island clocks there; a wall-lane source is not covered). The island it waits for keeps a prelude that lets it run up to that tick (`blocksAutonomousUnit`), so the arrival lands between its units. Staged arrivals (`CrossDimArrivals`) are published whole at the destination unit head. Vanilla resolves a portal inside the entity's tick (a slow destination stalls the server, no game tick passes): Main starts no next tick while an accepted cohort is queued (`NetherPortalTransfers.holdsNextTick`), except a head whose player waits for its own Main turn. The hold stops Main only. Main checks after the islands finished its tick (`MainClock.awaitsIslands`, at most until `MainClock.leadBound`), so a cohort sealed by a later unit holds from the next check; an island behind Main's tick (one that does not keep Main's pace, or that Main stopped waiting for at the bound) runs its late units meanwhile, so the carts queued behind the head lose at most the source island's lag behind Main at the check, plus one tick. The cohort's attempt reads island-owned chunks only, so the hold also runs a pending topology rebuild (a freshly loaded destination joins an island only there). Closed preparations release their tickets by real post-tick boundaries, never by the passes Main repeats between two ticks (`RegionScheduler.repeatingPostTickBoundary`). A hold ends with an error once Main is 20 s past its next tick's due time (half the `max-tick-time` when lower; the watchdog's measure), and its heads continue across ticks. Lock order: claims → reservation monitor → guard. `NetherPortalPreparation.serviceMain` pauses the pool only for a request with new Main work or a completed awaited load (`Request.wantsMainTurn`); an unchanged demand whose load runs is `awaitLoad`, not `requestMain`. | `Nether*Test` (15; the hold: `NetherNextTickHoldWiringTest`; the arrival tick: `NetherArrivalTickTest`), `CrossDimArrival*Test`, `CrossDimLinksTest`, `CrossDimProjectionTest`, `EndPlatformHandoffTest`, `T/parallelised/utils/PortalDestructiveEntryTest`, `PlayerDimensionTransitionTest`, `Pearl*Test` |
| Datapack functions | `FunctionAnalyzer.java`, `FunctionPlanner.java`, `FunctionFootprint.java`, `FunctionFootprints.java`, `FunctionPlan.java`, `FunctionIR.java`, `FunctionPartition.java`, `FunctionPassMark.java`, `RestingEntities.java`, `IslandFunctionHead.java`, `IslandFunctionScope.java`, `EnchantmentFunctionRouting.java`, `C/mixin/commands/ServerFunctionManagerMixin.java`, `TimerQueueMixin.java`, `ServerFunctionLibraryMixin.java`, `RunFunctionMixin.java`, `Island*GuardMixin.java` | `FunctionAnalyzer.beginReload` / `replaceAndActivate`, `FunctionPlanner.build`, `IslandFunctionHead.beginTickFunctions` / `runIslandHead` / `runMainPartition` / `dispatchLoopCallback`; `ServerFunctionManagerMixin.fabrolia$fenceFunction` | Classification is an allow-list. Functions keep vanilla's order: a tick root stays with Main when its lines look at what another function does beyond their entity's island, or when a line's command, or one of its conditions, changes what the line's own conditions ask beyond it (`FunctionPlanner.keepVanillaOrder`, from the footprints; a selector by a tag that no function gives to a player means no player), and in a tick in which a scheduled function is due that touches what the islands' tick functions look at, Main runs all of them (whole tick). A function pass on Main keeps the entities its lines summon or teleport. Each entity runs at most once per pass (`FunctionPassMark`: OWED → passId). An entity in a loaded chunk that does not tick (`RestingEntities`) runs at every head of the island whose cell it stands in, and a player on the death screen, whom only `@a` finds, at Main's listener tick (`IslandFunctionHead.runRemovedPlayerPass`). Owner-local bodies run inside `IslandFunctionScope` guards, and any violation fail-stops. An enchantment `run_function` body that is not owner-local runs exactly once on fenced Main while its island coordinator parks at that point of the entity tick (`EnchantmentFunctionRouting`); a worker that is not its island's exclusive coordinator leaves it to Main after the tick. A function another mod runs on a worker goes to Main too (`IslandMainCall`); inside an owner-local pass an unproven one fail-stops. | `FunctionPlanVerdictTest`, `FunctionOrderRulesTest`, `FunctionFootprintsTest`, `EnchantmentFunctionRoutingTest`, `FunctionPartitionedExecutionTest`, `RestingEntitiesTest`, `FunctionReloadTransactionTest`, `FunctionReloadTransactionWiringTest`, `ScheduledFunctionFenceScopeTest` |
| Commands / fences | `C/mixin/commands/CommandsMixin.java`, `IslandCommands.java`, `CommandShards.java`, `ConsoleCommandFenceScope.java`, `RconCommandFenceScope.java`, `PlayerCommandFenceScope.java`, `DedicatedServerConsoleCommandMixin.java`, `RconClientCommandFenceMixin.java`, `ManagementRpcFence.java`, `ManagementRpcFenceMixin.java`, `LockCircle.java`, `BaseCommandBlockMixin.java`, `TimeCommandMixin.java` | `CommandsMixin.fabrolia$fenceMainCommands` / `fabrolia$fenceParsedMainCommands`; `IslandCommands.routeCommandBlock`, `drainRoutedBatch` | A clean-root receipt (console, RCON or player) allows an unbounded fence; a receipt nobody uses (another mod stopped the command) just ends. Any other caller may hold a lock a unit needs: after 5 s its fence looks for a unit that waits for a lock of Main (`LockCircle`), and only then Main fail-stops; a unit that merely takes long is waited for. It never replays later. A method of vanilla's JSON-RPC management service (a Main task each, `Connection.dispatchIncomingRequest`) takes the same bounded fence unless it only reads (`ManagementRpcFence.READ_ONLY`; a mod's method is fenced); a RuntimeException of its body stays a JSON-RPC error. A command block whose only world access is a bounded set of non-living entities in its island's core cells (`kill`, or `tp`/`teleport` to a location, alone or behind `execute positioned`/`if|unless block` … `run`; proven on vanilla's own parse and checked per execution by `EntityCommandProof`) runs inline like `setblock`/`summon` and is not routed. Every routed island body runs under the all-island fence (no fenceless lane) with the routing island's L bound for the command-block tick guard. A coordinator parked inside a phase for its routed body lends its claim to that batch's own fence only (the unbounded batch and the bounded drain of Main's player-order waits): any other fence that meets it gives its frame back, drains the routed batch until that body ran and acquires again, so no foreign Main body runs in the middle of an island tick. A unit parked before its entity phase for the player order (`IslandCommands.parkUnitUntil`) lends to every fence. The acknowledgement is a field of the parked worker (`RegionWorkerThread.parkedCommandFence`, `parkedUnitFence`) and covers the idle islands its unit reserved for a copper container window. Two exceptions run under the parked island's claim alone, lent to Main (`IslandCommands.runUnderLentClaim`; Main lends only while it holds no fence, lease or claim; a body queued while Main runs a lent one is lent in the same drain, since the lend scans the queue again and a batch leaves bodies Main could lend queued instead of fencing them; one CAS on the receipt (`Invocation.lend`) decides between Main's lend and the coordinator's exit, and a coordinator that lost waits for the hand-back; a unit that holds a copper container window does not lend and takes the fence; `-Dfabrolia.riddenLend=false` restores the fence for both): the tick of a vehicle tree that carries a Main-owned player, at its place in the island's serial entity pass; and a command block's plain `tellraw @a` text (`PlayerObservation.plainBroadcast`, `Invocation.broadcastLend`), which reads Main's player list and each player's chat setting (as the worker broadcasts do) and writes the players' connections and its own block. Main lends such a broadcast only while the block still holds the routed command (else the fence), and both `CommandsMixin` wrappers pass exactly that dispatch (`IslandCommands.lentBroadcastDispatch`); any other dispatch inside the lend fails. | `ConsoleCommandFenceScopeTest`, `RconCommandFenceScopeTest`, `PlayerCommandFenceScopeTest`, `CommandsDirectExecutionFenceTest`, `DedicatedConsoleCommandFenceWiringTest`, `CommandRaidDrainAtomicAdmissionTest`, `RoutedCommandBlockWiringTest`, `IslandClockRoutedOwnerTimeTest`, `RiddenTreeOrdinalWiringTest`, `RiddenTreeLendTest`, `RiddenTreeLendWiringTest`, `EntityCommandProofTest`, `BroadcastLendWiringTest`, `ManagementRpcFenceTest`, `LockCircleTest` |
| Advancements | `C/parallelised/advancement/AdvancementBuffer.java`, `AdvancementOwnership.java`, `AdvancementRewardRouting.java`, `AdvancementBatchScope.java`, `C/mixin/advancement/SimpleCriterionTriggerMixin.java`, `PlayerAdvancementsMixin.java` | `AdvancementBuffer.trigger`, `applyHere`, `applyDeferred`, `beginTickHeadWindow`, `drainBeforeRemoval` | Advancements are evaluated and awarded on the player's owner thread. A reward the owner may not run and every trigger elsewhere go to ONE Main FIFO (`ROUTED`). Main applies it at once while the island's coordinator parks (`applyHere`), in a function pass after the line that granted it; Main then runs the rest of that pass. The work of triggers that repeat every tick and of a thread that cannot wait stays for the next tick head. Another mod's award, revoke, flush or reload off the owner runs at once on Main under the fence (`mutateOnOwner`, `runQuiescent`), one that changes nothing without it; a mod's own thread waits for Main there, a region worker outside an island tick throws. | `T/parallelised/advancement/AdvancementOwnerRoutingTest`, `AdvancementBatchScopeOwnershipTest` |
| Mod calls beyond the island | `IslandMainCall.java`, `IslandModCommands.java`, `PlayerTrackerChange.java`, `ForeignEntityEffects.java`, `DistantItems.java`, `RegionAccessDetector.java`, `FabroliaLocks.java`, `LockCircle.java`; the hooks are in `ServerPlayerMixin`, `EntityMixin`, `LivingEntityMixin`, `InventoryMixin`, `PlayerEquipmentMixin`, `ServerGamePacketListenerIslandMixin`, `PlayerListMixin`, `MinecraftServerMixin`, `ServerChunkCacheMixin`, `ServerLevelMixin`, `LevelMixin`, `CommandsMixin`, `ServerFunctionManagerMixin` | `IslandMainCall.call` / `run` / `callNow` / `runNow`; `ForeignEntityEffects.isForeign`; `RegionAccessDetector.onBlockWrite` | Main continues the parked tick, so inside a routed body it needs no monitor of an entity, an island, an `EffectMap` or an item guard (`FabroliaLocks.entityLock`, `mainRunsForIsland`): lock those only through `FabroliaLocks`. A label is a static text. A command stays on the island only when it sends messages or changes its own source (`staysInIsland`), or when `routeCommandBlock` proved it. Vanilla code that reads the items of every player in every tick runs inside `DistantItems.onlyGlance`, or each of its looks would stop all islands. A block write that leaves the island without a mod on the stack is our own defect and still fail-stops. | `IslandMainCallTest`, `IslandModCommandsTest`, `ForeignEntityEffectsTest`, `DistantItemsTest`, `RegionAccessDetectorTest`, `LockCircleTest`, `EffectMapTest` |
| Mod work on Main | `ForeignMainWork.java`, `C/compat/ForeignTickHandlers.java` (mixin handlers in the tick methods), `C/mixin/modwork/`; Fabric: `fabric/…/fabric/compat/TickListeners.java` (one window per listener); NeoForge: `neoforge/…/mixin/event/MinecraftServerMixin.java` (one per event); `MinecraftServerMixin.fabrolia$ownModTask`, `PlayerInteractionOwnerMixin.fabrolia$ownMenuPayload`, `CustomSpawnerFence` | `ForeignMainWork.run` / `runEvent` / `runPacket` / `enterTask` / `enterWait`; `changes*` and `reads*` | A hook asks `ForeignMainWork.open()` first (a plain static read) and sits before vanilla's first look at what it changes and outside every Fabrolia lock, because it may wait for an island. A first block write waits; a first change of an entity or item only tries, since the look is over. A proven lock circle ends the wait, and that source never waits again. Under a held fence there is no window and nothing is learned. A level quiesce skips the islands a window holds. | `ForeignMainWorkTest`, `ForeignTickHandlersTest` |
| Raids | `RaidIslandDispatch.java`, `RaidOwnership.java`, `C/mixin/world/RaidsTickMixin.java`, `RaidsOmenRouteMixin.java` | `RaidIslandDispatch.service` (unit), `dispatch` (Main), `assignCreated`, `reassignAfterTopology` | Raids tick once per owner unit, after scheduled ticks and before block events. A raid with a foreign owner runs under the Main fence. | `RaidOwnershipTest`, `RaidInertDispatchTest`, `RaidVillageParityTest`, `RaidSpawnAdmissionParityTest` |
| Entity search | `C/mixin/entity/EntityLookupMixin.java`, `C/parallelised/utils/VisibleEntityOrder.java`, `FunctionPartition.java` | `VisibleEntityOrder.enter` / `leave` (`EntityLookup.add` / `remove`), `FunctionPassMark.fabrolia$visibleOrder` | Vanilla's `byId` is a linked map: `@e` without a place, `limit=1` and the ties of `sort=nearest` go from the oldest visible entity to the newest. The concurrent map has no order, so every walk takes `VisibleEntityOrder`; a partitioned pass sorts by the same numbers. Two islands that add at the same moment do so in either order. | `VisibleEntityOrderTest`, `FunctionPartitionedExecutionTest` |
| Entity load/unload status | `C/mixin/server/PersistentEntityUnloadRetryMixin.java`, `IslandUnitAdmission.java` | `fabrolia$serializeUnloadStatusMutation`, `fabrolia$applyPendingStatusTransitions`, `fabrolia$applyStatusesBeforePendingLoads` | Visibility changes hold the chunk owner's claim and preserve per-chunk order. Progress polls skip busy chunks during ticks and vanilla managed entity-load waits, so a suspended login does not wait for another world tick. Unavailable claims remain non-blocking. A false entity store is retried every pass (vanilla contract restored over C2ME); `IslandUnitAdmission.EntityUnloadRetryAges` only ages pending retries for the 60 s stranded-chunk WARN. | `T/mixin/server/EntityStatusOwnerTransactionTest`, `EntityUnloadStarvationAdmissionTest`, `EntityUnloadRetryAgesTest` |
| Saves / autosave | `C/save/AsyncSaveWriter.java`, `SaveDurability.java`, `PlayerFileJobs.java`, `DeferredSavedDataEncodes.java`, `IslandSaveGroup.java`, `C/mixin/server/PlayerListMixin.java`, `PlayerDataStorageSaveMixin.java`, `LevelStorageAccessSaveMixin.java`, `SavedDataStorageEncodeMixin.java` | `MinecraftServerMixin.fabrolia$quiesceIslandsForServerSave`, `PlayerListMixin.fabrolia$ownerSafePlayerSave`, `AsyncSaveWriter.submit` / `awaitAll` | Snapshots are taken under the claims, including mutable scoreboard text. Scoreboard encoding and file writes run asynchronously, in order per file. A leaving player's save is always durable. | `T/save/AsyncSaveWriterTest`, `PlayerFileJobsTest`, `DeferredSavedDataEncodesTest`, `IslandSaveGroupTest`, `IslandIncrementalSaveAdmissionTest`, `TickSaveRaceTest` |
| POI | `C/utils/PoiStripes.java`, `PoiChunkLoadFence.java`, `FabroliaPoiTracker.java`, `FabroliaPoiLoadGate.java`, `PoiPublicationFence.java`, `PoiChangeOrder.java`, `C/mixin/entity/movement/PoiManagerMixin.java`, `PoiManagerDistanceMixin.java`, `C/mixin/world/SectionStorageMixin.java`, `ServerLevelPortalPreparationMixin.java` | `PoiStripes.takeTicketAtomically`, `PoiChunkLoadFence.runExclusively`, `PoiPublicationFence.submit`, `fabrolia$drainOnQuery`, `fabrolia$trackPortalPublication` | Never take a second stripe while holding one. The tracker is updated holding no POI lock. Distance queries drain accepted notifications before graph relaxation, without requesting additional POI loads. A block change's POI add/remove runs inline on the simulation thread that changed the block (vanilla `server.execute` on the ticking thread); only `nether_portal` callbacks enter the publication fence. Those, and changes of the world generation and of commands inside a server task, wait in Main's queue; a later change of the same position queues up behind them (`PoiChangeOrder`). | `PoiChunkLoadFenceTest`, `PoiPublicationFenceTest`, `PoiChangeOrderTest`, `PoiTakeTicketAtomicityTest`, `PoiTrackerDeferralTest`, `PoiBlockChangeCallbackTest`, `T/utils/PoiSectionReadSnapshotTest` |
| c2me / lithium / vmp / carpet / servux | `C/mixin/c2me/`, `C/mixin/lithium/`, `C/mixin/vmp/`, `C/mixin/carpet/`, `C/mixin/servux/ServuxStructureWatchMainRouteMixin.java`, `C2meStrandHeal.java`, `WorkerChunkCache.java`, `C/vmp/PublishedLong2ObjectMap.java`, `CarpetPlayerMutationRouter.java`, `CarpetTpsLines.java`, `C/mixin/utils/MixinCanceller.java`, `C/compat/OtherModOptions.java` | `MixinCanceller.shouldCancel` (drops Fabrolia's c2me/lithium/vmp mixins when that mod is absent or does not apply the mixin they belong to, and cancels conflicting upstream mixins); carpet and servux use `@Pseudo` | Fabrolia diagnoses c2me broken strands but never restarts an upgrade. Carpet mutations go through the A5 Main FIFO. Third-party hooks on `ChunkMap.markChunkPendingToSend` may fire on island workers; Servux's structure tracking is routed to Main. Lithium's `lithium$getLoadedExistingBlockEntity` answers on region workers from a loaded-only read (`FabroliaLithiumLevelActorThreadMixin`): its hopper cache of composter containers is invalidated through that lookup. | `T/mixin/c2me/C2me*WiringTest`, `T/mixin/lithium/LithiumLevelActorThreadWiringTest`, `T/mixin/utils/LithiumAiTaskCancellationTest`, `OtherModOptionsTest`, `T/mixin/carpet/Carpet*Test`, `C2meStrandHealTest`, `WorkerChunkCacheTest`, `T/vmp/PublishedLong2ObjectMapTest`, `T/mixin/vmp/VmpPairingRefreshWiringTest` |
| Vanilla's debug renderers | `DebugSynchronizersAccess.java`, `C/mixin/world/LevelDebugSynchronizersMixin.java`, `TrackingDebugSynchronizerMixin.java`, `TrackingDebugSynchronizerSourceMixin.java`, `ServerLevelMixin.fabrolia$admitLevelDebugSynchronizersTick` | `fabrolia$readsWorldNext`, `fabrolia$awake` | Any subscription of an operator (F3+2 too) makes every level register the sources of all renderers, from the islands. The collections are concurrent; Main polls live mobs and blocks behind an all-island fence, one per tick and only in a level whose players look at such a renderer. |
| Shared state of other mods | `C/compat/ModSharedState.java` (the table), `SharedCollections.java`, `ThreadFields.java`, `ThreadWireHandlers.java`, `SharedTurn.java`, `SharedTurnTransform.java`, `C/regions/IslandModState.java`, `C/mixin/compat/ModSharedStateMixin.java`, `AlternateCurrentWireHandlerMixin.java`; for the loaders' data attachments of a level and of the server `SharedAttachments.java` and the mixins in `attachment` of both loaders | `SynchronisePlugin.shouldApplyMixin` (only classes that exist and whose mod is loaded) and `postApply` → `ModSharedState.apply` | A plain map, list or "inside this call" field a mod keeps once per server is used by several islands, or by an island and Main, at once. One entry per place: `monitor` (the body never waits for another thread), `turn` (`SharedTurn`: one thread at a time in a body that may wait, such as an app of Carpet; a thread gives its turn away while it waits for Main, and Main while it waits for an island), `shared` (a concurrent collection in the field), `perThread*` (the value belongs to the running call), `perIslandMap` (each island has its own objects, such as the loaders' fake players) or `inServerTick` (code that asks for the server thread hears "yes" in an island's tick). A mod version without the named member logs one WARN and stays unchanged. The target list of the empty mixin and `ModSharedState.owners()` must be equal. | `T/compat/ModSharedStateTest` (`-Pfabrolia.modJars=dir:dir` checks the table against real mod jars), `SharedAttachmentsTest`, `SharedTurnTest`, `IslandModStateTest`, `IslandServerTasksTest` |
| Metrics / TPS HUD | `TpsHud.java`, `TpsWindow.java`, `IslandMetrics.java`, `MainFallbackStats.java`, `C/utils/TickStats.java`, `C/commands/StatsCommand.java` | `TpsHud.tick` / `toggle`, `/fabrolia stats`, `/fabrolia regions tps`, `regions debug fallbacks [reset]` | Island TPS = completed units per real second, never clamped. Reads within one window are idempotent. `TpsHud.tick` samples every island once per second (`IslandMetrics.sampleAll`), averaging the last five seconds; an unmeasured window is NaN ("measuring"), never 0. Island health (`IslandMetrics.classify`) uses the rate only, never the clock offset to game time (islands make up lost ticks back to back up to Main's game time). `MainFallbackStats` counts A5 island-to-Main handoffs, Main entity-tick fallbacks and all-island fences per cause (packet class, payload channel, fence operation) only on those slow paths; client-chosen keys are capped. Its wait ledger records Main's blocked time per caller (the first three stack frames outside the wait code, read only after a wait): every all-island fence of `IslandCommands.quiesceAllExcept` (wait and hold), contended `IslandCommands.mainClaim` and the blocking `IslandBuckets.waitForRemaining` of complete drains; the pool pause and per-level `quiesceAllIslands` are not covered. Island stops by standing service requests are recorded per lane (request until served). Info-command layout: `C/commands/InfoText.java`; read-only replies use `sendSystemMessage` (`sendSuccess` is dropped while `sendCommandFeedback` is off). | `TpsWindowTest`, `TpsHudDimColorTest`, `CarpetTpsLinesTest`, `IslandTpsSamplingWiringTest`, `InfoTextTest`, `MainFallbackStatsTest` |
| Config | `C/config/FabroliaConfig.java` (static fields = live values), `fabric/src/main/java/com/axalotl/fabrolia/fabric/config/FabroliaConfig.java`, `neoforge/src/main/java/com/axalotl/fabrolia/neoforge/config/FabroliaConfig.java`, `C/commands/ConfigCommand.java` | Fields are read directly (`FabroliaConfig.enableRegionThreading`). Getters exist for derived values (`getRegionWorkerCount`). Reload: `/fabrolia config reload` → `PlatformUtils.reloadConfig` → `RegionalPlayerEntityTicksV2.applyConfiguredPreference`. | `useRegionColorGate` keeps the color gate on while region threading or the scheduler is active. Add a new key to the common class AND both loader persisters. | `PlayerTickExperimentRemovalTest` (reads all three sources), `EntitySafetyPolicyTest` |
| Debug commands | `C/commands/RegionCommand.java`, `TickInspector.java` | `RegionCommand.register`: `regions here\|player\|list\|top\|ticks\|tps\|debug <islandsummary\|islandsraw\|fallbacks\|cmdstats\|orderids\|…>` | `TickInspector` runs on Main under the command fence and deletes only explicitly listed entries. | `CommandMainPublicationFailStopWiringTest`, `CommandEntityCatchEdgeWiringTest` |

Commands are registered in `FabroliaCommand.register` (bare `/fabrolia` and `help` → `HelpCommand.show`) → `ConfigCommand.registerConfig`, `StatsCommand.registerStatus`, `RegionCommand.register`, `FunctionsCommand.register`. Call sites: `fabric/src/main/java/com/axalotl/fabrolia/fabric/FabroliaFabric.java` (`CommandRegistrationCallback`) and `neoforge/src/main/java/com/axalotl/fabrolia/neoforge/FabroliaNeoForge.java` (`registerCommandsEvent`).

## 8. Where to look when…

| Symptom / question | Look here |
|---|---|
| Crash stack shows `fabrolia$X` in vanilla class `Y` | That is a mixin handler. Grep `fabrolia\$X` under `C/mixin/`; the class is usually `YMixin` in `C/mixin/<area>/` (areas: server, world, entity, network, commands, advancement, utils, compat, c2me, lithium, vmp, carpet, servux). Registered in `common/src/main/resources/fabrolia.common.mixins.json` (plus `fabric/src/main/resources/fabrolia.fabric.mixins.json`, `neoforge/src/main/resources/fabrolia.neoforge.mixins.json`). Frames named `handler$xxx$fabrolia$X` are the same handler. |
| Stack shows `synchronized` on a vanilla method, or fastutil maps swapped for concurrent ones | `C/mixin/utils/SynchronisePlugin.java` (the common config's mixin plugin; adds ACC_SYNCHRONIZED via `SyncAllMixin`, and on Fabric to 13 fastutil classes via `FastUtilSynchronizeMixin` in the optional config `fabrolia.fastutil.mixins.json`) |
| A mod's class shows `C/compat/` helpers, or a WARN says Fabrolia does not know this version of a mod | `C/compat/ModSharedState.java`: the table of other mods' shared state. Compare its entry with the mod's current class. |
| WARN "Shared code of another mod … did not get its turn" | `SharedTurn`: code that runs one thread at a time held its turn for a second (a long script), or a lock circle was ended this way. |
| A compat mixin did not apply / an upstream mixin is missing | `C/mixin/utils/MixinCanceller.java` |
| `BlockEntity.onLoad()` (NeoForge) or Balm's `OnLoadHandler` (Fabric) not called, or `Level.freshBlockEntities` growing | `FreshBlockEntities`: the loader's or Balm's `onLoad` list is replaced by the queue of the chunk's owner (`neoforge/src/main/java/com/axalotl/fabrolia/neoforge/mixin/world/LevelFreshBlockEntitiesMixin.java`, `fabric/src/main/java/com/axalotl/fabrolia/fabric/compat/BalmFreshBlockEntities.java`); an island drains its queue at the head of `IslandBlockEntityTicks.tickIslandCells`, Main at the head of `LevelMixin`'s block-entity tick; a topology rebuild hands every queued entry to its chunk's new owner (`FreshBlockEntities.carryAtRebuild`, counter `freshBeCarried`); when the islands stop, what is left goes back to that list (`returnToLoader`). |
| NeoForge only: drops or block placements lost, `BlockDropsEvent`/`BlockSnapshot` null | NeoForge keeps drop capture (`Block.capturedDrops`, static) and block-snapshot capture (`Level.captureBlockSnapshots`, per dimension) as shared state; Fabrolia makes both per thread: `neoforge/src/main/java/com/axalotl/fabrolia/neoforge/world/BlockSnapshotCapture.java`, `neoforge/src/main/java/com/axalotl/fabrolia/neoforge/mixin/world/`. |
| NeoForge only: a client without NeoForge is thrown out with "Network Protocol Error" at login (`Duplicate handler name: neoforge:vanilla_filter`) | `NetworkFiltersMixin`: NeoForge replaces the packet filters on the network thread and on the server thread at once; the mixin lets one thread at a time do it. |
| Server stopped with a "fatal" / first failure from a worker | `RegionWorkerPool.publishFatalFailure`, `RegionScheduler.publishFatalAndSelectWinner`, `throwWorkerFailureIfAny`. The original stack is the worker's. |
| TPS drop on one island | `/fabrolia regions tps`, `/fabrolia regions debug islandsummary`, `regions top`. Code: `IslandMetrics`, `IslandTickUnit.runCoordinated` phases, `IslandScheduledTicks.recordHold` (HOLD streaks), `TemporalControl`. |
| Island not advancing at all (HOLD / stuck) | `ScheduledTickIslandAdmission.classify`, `IslandScheduledTicks.preflightIslandScheduled`, `PIsland.mainInterest()`, `EntityBarrierWatchdog` |
| Main MSPT high | `/fabrolia stats`, `C/utils/TickStats.java`, `ParallelProcessor.pumpUntilDone`, MAIN_SYNC drains (`RegionScheduler.IslandBuckets`, `MainSyncService`), the global lane `dispatchEntityPhase(globalDomain…)`, `GlobalBlockUpdateDrain`, `ChunkDelivery.sendNextChunks` |
| Main hangs / deadlock | Lock-order comments (§9). `RegionMainBlockingWaitGuard.failIfCurrentThreadParticipates`, `IslandServerTasks` (a task that an island's tick waits for runs inside the tick), `SharedTurn`, `IslandCommands.mainClaim` (pumps while spinning), watchdog: `fabric/src/main/java/com/axalotl/fabrolia/fabric/mixin/server/ServerWatchdogMixin.java`. Main spinning in `RegionWorkerPool.pauseExactTurnAndAwait` / `stop`: a pool obligation (`externalObligations`) whose only servicer is Main; every such venue must be drained by the progress lambdas (`RegionScheduler.pauseExactPlayerTurn`, stop `drainProgress`) and the fail-stop sweep (`RegionScheduler.cancelFailedGenerationQueues`), e.g. `PassiveConnectionLoops` |
| A datapack behaves differently | `/fabrolia functions plan` (verdict per line). Code: `FunctionPlanner`, `IslandFunctionHead`, `IslandFunctionScope`, `C/mixin/commands/Island*GuardMixin.java`, `TimerQueueMixin`. Island functions run at island cadence L. |
| A command misbehaves or fail-stops | `CommandsMixin`, `IslandCommands.quiesceAllExcept`, `*CommandFenceScope`. Command blocks: `IslandCommands.routeCommandBlock`. A command another mod runs in an island tick: `IslandModCommands`. |
| Log line "… runs on the server thread, because it reaches beyond the island" | `IslandMainCall` made a call of the named mod on Main. Harmless, but each one costs an all-island fence (a quick row of them shares one); count them with `regions debug cmdstats` (`modCalls`, `modCallsLater`, `modCallsTakenBack`, `modLooks`). |
| Log line "… changes the world from the server thread" | `ForeignMainWork` saw the first change of the named mod's code on Main. From then on Main waits for the islands it works on: `regions debug fallbacks` lists the code (`known`) and its waits ("mod work: …"). |
| Packets out of order | `ConnectionOutbox` (per-connection FIFO, `WorkerScope`), `ConnectionIslandPlayerMixin.fabrolia$orderedOffLoopSend`, `AsyncIslandPacketPolicy` (one `MAIN_FIFO` packet orders everything after it), `IslandPlayerTurnSession.enqueuePacket`. Packets around a protocol switch (reconfiguration, `EncoderException` "Sending unknown packet" / "Pipeline has no outbound protocol configured"): `ConnectionOutbox.offerChannelOperation` (26.4's switch is asynchronous; so is `Connection.disconnectNonBlocking`'s close, `ConnectionIslandPlayerMixin.fabrolia$orderedNonBlockingClose`), `ReconfigurationDeparture` (`switchToConfig` under the all-island fence, tracker removals committed before `StartConfiguration`, earlier staged pairings of the leaving viewer applied first; behind an entered Nether transfer deferred via `NetherPortalPlayerAccess.deferReconfiguration`, then parked for one listener tick so the teleport's health/experience resend precedes the switch; between a player's early and late half parked until the late half closed; a request on a region worker handed to Main; a second request, or one after the disconnect, dropped; one nested in another player's departure runs inline; Carpet fakes owe no listener tick; at `/stop` `PlayerList.removeAllForShutdown` HEAD runs `settleAtServerStop`: a player inside its island turn or with a retained A5 disconnect settles its own A5 work first via `AsyncIslandPlayerTicks.settleOwnWorkAtStop` (its queued Main-ingress drain closes the late half, the player's own unentered commands ahead of that late half moved behind it first and left to the disconnect's terminal capture, the retained disconnect runs once, claimed against its published task; the rest of the server queue is never run there), then every parked chain), `ReconfigurationDepartureTest`, `NetherReconfigurationDeferralTest` |
| A new or mod packet is handled wrongly | `AsyncIslandPacketPolicy` `AUDITED_26_3` (unknown classes go to `MAIN_FIFO`), `VanillaPacketHandlerCoverageTest` |
| Block not updating for players | `ServerChunkCacheMixin.fabrolia$queueIslandBlockUpdate` / `fabrolia$flushIslandBlockUpdates`, `GlobalBlockUpdateDrain`, `ChunkHolderMixin`, `AsyncIslandPlayerTicks.sendPredictedBlockCorrections` |
| Chunks not arriving / client stuck loading | `ChunkDelivery` (state machine; `liveness`, `sealPending`), `FabroliaPlayerChunkSenderMixin`, `ChunkBatchAckReplay` |
| A mod's data of a chunk does not arrive (attachments, components, `ChunkWatchEvent.Sent`) | log line "Chunk sending runs code of", `ChunkSendHooks`, `VanillaChunkSends` (`PlayerState.pendingChunkSent`, `Owed`) |
| Entity invisible / ghost / not tracked | `IslandEntityTracking` (`route`, `flush`), `NearbyEntityTrackingMixin`, `TrackerIndexChanges`, `ChunkMapTrackedEntityMixin` |
| Mob spawning differs | `ServerChunkCacheMixin.fabrolia$tickIslandChunks`, `NaturalSpawnChunks`, `SpawnProbe`, `SpawnCapLanes`, `SpawnCensus`, `LocalCapPackReservation`. |
| Redstone / scheduled-tick timing differs | `IslandScheduledTicks`, `TickDomains` (clock domain per container), `LevelTicksMixin`, `CausalScheduledTickIndex`; repair: `regions ticks` (`TickInspector`) |
| Light wrong; a daylight detector, a burning mob or a spawn sees a change a tick early or late | `OwedLight` (counters `lightBlocks`, `lightHandedOver`, `lightSwept` in `regions debug orderids`), `LevelChunkMixin.fabrolia$checkLightAfterTheTick`, `ThreadedLevelLightEngineMixin` |
| Hopper / furnace / BE timing | `IslandBlockEntityTicks`, `BlockEntitySleepDomains`, `HopperClockHeal`, `C/mixin/lithium/FabroliaLithiumHopperSleepMixin.java`; first tick (block entities and scheduled ticks) in a chunk that just started ticking: `NewlyTickingChunks` (counters `newlyTicking*` in `regions debug orderids`) |
| Portal / dimension bug | `EntityHandlePortalMixin` → `NetherPortalTransfers` / `PlayerDimensionTransition.deferPortal`; non-players: `CrossDimTeleportMixin` → `CrossDimArrivals`; end platform: `EndPlatformHandoff` |
| Ender pearls lost / chunk tickets | `C/parallelised/utils/PearlRegistration.java`, `PearlLoadRecovery.java`, `C/utils/PearlTicketHold.java`, `PearlTrace.java`; a landing when the owner leaves: `C/regions/PearlLandings.java`; the order of added and removed tickets: `C/regions/TicketsOnTheWay.java` |
| Raid behaves oddly | `RaidIslandDispatch`, `RaidOwnership`, `RaidsOmenRouteMixin`; village checks: POI timing (`ServerLevelPortalPreparationMixin.fabrolia$trackPortalPublication`, `PoiManagerDistanceMixin`) |
| Advancement not granted / reward late | `AdvancementBuffer` (owner vs `ROUTED`), `AdvancementRewardRouting` |
| Save/autosave spike | `MinecraftServerMixin.fabrolia$quiesceIslandsForServerSave` (all-island fence), `IslandSaveGroup`, `AsyncSaveWriter` (logs writes stuck >10 s), `DeferredSavedDataEncodes` |
| Memory growth | Region map: `RegionizedServer.evictIdleRegions` / `evictIdleGlobalRegionsAtQuiesce`, `ThreadedRegionizer.evictIdle`. Bounded backlogs: `BoundedPendingQueue`. Island state lives on `PIsland`. Check routed FIFOs: `AdvancementBuffer.ROUTED`, `IslandCommands` routed batch, `AsyncIslandPlayerTicks` Main ingress. |
| Island merge/split surprises | `IslandRegistry.applyRebuildCells` (survivor rules), `RegionizedServer.rebuildIslandsBody`, `regions debug islandsummary` |
| A config key | `C/config/FabroliaConfig.java` (static field, read directly). The file is `config/fabrolia.toml`, written by the loader's `FabroliaConfig` (Fabric: flat `ENTRIES`; NeoForge: `ModConfigSpec`). Runtime: `/fabrolia config`. Only the 11 keys of the README table are persisted; internal levers (`regionEventScheduler`, `fabroliaRedstoneCrossRegionGuard`) are static fields without a file key that only tests change. |
| A `/fabrolia ...` command | `C/commands/FabroliaCommand.java` → `RegionCommand`, `StatsCommand`, `ConfigCommand`, `FunctionsCommand`. Permissions: `C/platform/PlatformPermission.java`. |
| Startup / shutdown order | `FabroliaFabric.onInitialize` / `FabroliaNeoForge`: `ParallelProcessor.setupThreadPool`, `RegionScheduler.start`; `ServerStopRuntimeMixin` of each loader: `ParallelProcessor.stopServerRuntime`, ahead of every other mod's stop listener; after a failure `RegionScheduler.retireForFinalSave` and `StopAfterFailure` (§9) |
| Something must run "on the owner" from outside | `C/api/FabroliaIslandApi.java` (`executeOnOwner`, `causalHandoff`), `CommandShards.enqueueIslandTask` |

## 9. Conventions for editing

### Fail-stop helpers
All are in `C/regions/RegionScheduler.java`; the pool-side twins are in `RegionWorkerPool`. A failure on any thread is generation-fatal. The first Throwable wins, and the server stops rather than continuing in a torn state. Do not catch-and-continue.

| Helper | Use when |
|---|---|
| `runSuccessBodyIfHealthy(Runnable)` / `callSuccessBooleanIfHealthy` | Running any fallible stage, such as a vanilla sub-phase or a hook body. It enters the body only if no fatal has won first. It never runs the body while holding the lifecycle monitor. |
| `commitSuccessIfHealthy(Runnable)` | Publishing a prepared success: only fixed, non-blocking field/atomic writes. Do fallible queue publication before it. `commitSuccessIfHealthy(() -> {})` is the post-cleanup success cut. |
| `publishFatalAndSelectWinner(Throwable)` | In a catch on Main: publish the failure and get the authoritative winner to rethrow. A concurrent earlier winner stays primary. |
| `throwWorkerFailureIfAny()` | At poll points (Main task poll, connection tick, pump loops) to surface a worker failure unchanged. Not an admission gate: check-then-run is not atomic (`CommandEntityCatchEdgeWiringTest`). |

Canonical shape: `try { runSuccessBodyIfHealthy(body) } catch (t) { w = publishFatalAndSelectWinner(t); cleanup; commitSuccessIfHealthy(() -> {}); throw w; }`. Examples: `MinecraftServerMixin.fabrolia$regionalPlayerServerPhase`, `RegionizedServer.rebuildIslandsIfDirty`.
An entity's tick failure becomes fatal behind vanilla's `guardEntityTick`, not in the tick guards of `ServerLevelMixin`: NeoForge's `removeErroringEntities` and ticking-entity fixers contain it there (`ParallelProcessor.tickVanillaGuarded`).
Cleanup failures are attached to the selected primary with `FailStops.mergeFailure` (or `mergeFailureCapped` in loops), and the winner is rethrown unchanged with `FailStops.rethrow`; do not add private copies of these helpers.
The stop after a failure is vanilla's stop after a crash: `ParallelProcessor.stopServerRuntime` ends both runtimes, `RegionScheduler.retireForFinalSave` retires the failed generation and opens its gates, `StopAfterFailure.save` saves the players and chunks as they are, and `stopServer` goes on to its end. Work queued for the failed tick is cancelled, never run. From then on a failure belongs to its caller only. While a worker may still run, nothing is saved.

### Thread checks
- Physical Main: `RegionalPlayerEntityTicksV2.isPhysicalServerThread(server)`. `PacketProcessor.isSameThread()` is also true during A5 packet replay (`PacketProcessorPlayerTickMixin`).
- Worker: `Thread.currentThread() instanceof RegionWorkerThread w`, then `w.currentRegion` / `w.currentDomain`. `currentRegion == null` on a worker means a unit coordinator. Helper: `RegionScheduler.isRegionWorker`.
- Any Fabrolia execution thread: `ParallelProcessor.isServerExecutionThread`. Player ownership: `PlayerTurnOwnership.currentThreadOwns`.
- Never block a worker on a Main task: `RegionMainBlockingWaitGuard.failIfCurrentThreadParticipates`. A mod that waits for
  the server's task in an island's tick (`server.submit(…).join()`, `executeBlocking`, `supplyAsync(…, server)`) gets
  vanilla's answer: `BlockableEventLoopMixin` runs the task inside the call (`IslandServerTasks`). A plain
  `server.execute` goes to Main and runs later.
- Monitor checks on a per-entity path: `Thread.holdsLock` is a JNI call (on macOS/AArch64 it also toggles the JIT write
  protection twice); dropping the two checks per tracker publication cut island CPU by ~3.7 % in a mixed-load benchmark. The island's
  tracker publication proves its monitor at build time instead: `route` runs only in the ServerEntity wrapper's `synchronized (tracker)`,
  `publishCurrent` calls `publishAndPairHeld` inside its own `synchronized (tracker)`; every other entry keeps the runtime
  check (`IslandEntityTrackingWiringTest.trackerPublicationProvesItsMonitorAtBuildTime`).

### Lock / claim order (stated in code)
- `Region.java`: admission lock "region -> pool". The evictor, Main only: region → neighbour → pool (`RegionScheduler.java`).
- `RegionScheduler.java`: `LIFECYCLE_LOCK` → `RegionWorkerPool` lifecycle monitor. Never hold `LIFECYCLE_LOCK` while joining.
- `EpochDomain.java`: level topology READ, then the domain READ. The WRITE side never takes the level lock.
- `RegionizedServer.java` (`globalArrivalsLock`): topology read → this monitor → island queue / leaf tracker. Never wait or mutate the world under them.
- `TickDomains.java`: "GLOBAL LOCK ORDER: block lane first, fluid second". `TickStripes.java`: visibility → block-lane stripes ascending → fluid-lane stripes ascending → slice state → container monitor; checked at every non-reentrant acquisition.
- `BlockEntityTickerAccess.java`: acquire after graph/region locks, and never while running ticker bodies.
- `NetherPortalTransfers.java`: claims → reservation monitor → guard.
- `PoiStripes.java`: at most one stripe at a time.
- `FabroliaLocks.itemTickLaneOr`: the outer serial lane comes before either endpoint guard.
- `FabroliaLocks.entityLock` / `tickLockOr`: a coordinator may park for Main inside these monitors, so no other island may ever wait for one of them. Outside a region the tick monitor is the island's own (`PIsland.tickLock`), never one shared by all islands.
- `IslandCommands.java`: every Main claim spin must keep servicing chunk executors, or you get an ABBA deadlock.
- `ParallelProcessor.java`: never drain the `MinecraftServer` task queue from a barrier.
- `ChunkDelivery.java`: the sender/Main never waits for an island claim. `VanillaChunkSends` runs other mods' code only in islands Main gets at once, and comes back for the rest.

### Mixins
- Class name: `<VanillaClass>Mixin` (`*Accessor` / `*Invoker` for duck interfaces). Integration mixins are named `FabroliaC2me*`, `FabroliaLithium*` or `FabroliaVmp*`.
- Handler, `@Unique` field and duck-method names use the `fabrolia$` prefix. A few legacy handlers lack it, e.g. `ServerLevelMixin.overwriteEntityTicking`, `ChunkHolderMixin.wrapBroadcastChanges` and `LevelTicksMixin.wrapAddContainer`.
- Mixins must not declare non-private static methods (`T/mixin/MixinStaticMethodVisibilityTest`).
- `@Shadow` field initializers must not write vanilla-owned fields (`T/mixin/MixinShadowStateOwnershipTest`).

### Tests (`common/`, JUnit 5; `./gradlew :common:test`)
- **Pure unit / model tests** exercise package-private classes directly. Examples: `IslandPlayerTurnSessionTest`, `ConnectionOutboxTest`, `SpawnCapLanesTest`, `T/save/AsyncSaveWriterTest`.
- **Source-text "wiring" tests** read `src/main/java/...` with `Files.readString` and assert exact strings or call order. They read through the shared `TestSources` helpers (`fabroliaSource`, `commonSource`, `section`, `occurrences`, …). A refactor that renames, reorders or moves a pinned call fails these tests, so update them deliberately and keep the asserted invariant. Main ones:
  - `ResidualFailStopWiringTest`, `VanillaFailurePropagationWiringTest`, `SuccessTailFailStopWiringTest`, `WorldTailFailStopWiringTest`, `MainExecutorFailStopWiringTest`, `CommandMainPublicationFailStopWiringTest` (fail-stop shape)
  - `RegionizedSuccessReceiptWiringTest`, `IslandBarrierWatchdogTest` (RegionizedServer, RegionWorkerPool)
  - `ChunkDeliverySuccessLinearizationWiringTest`, `IslandBlockPublicationWiringTest` (unit tail order, block-update slot)
  - `CommandEntityCatchEdgeWiringTest`, `FunctionReloadTransactionWiringTest`, `ScheduledFunctionFenceScopeTest`
  - `TickContainerWriteShapedApiTest`, `CausalScheduledTickIndexWiringTest`
  - `T/parallelised/utils/PearlLifecycleWiringTest`, `PlayerTickExperimentRemovalTest` (config sources)
- **Bytecode / jar tests** use ASM to read compiled classes, upstream jars or the mixin JSON. Examples: `T/mixin/utils/SynchronisePluginNavExemptionTest`, `T/mixin/utils/LithiumAiTaskCancellationTest`, `T/mixin/c2me/C2meServerLevelActorThreadWiringTest`, `T/mixin/lithium/LithiumLevelActorThreadWiringTest`, `T/mixin/vmp/VmpPlayerTrackingLockWiringTest`, `PlayerTickV2WiringTest`.
- Test helper/fixture files that are not tests: `TestDedicatedServer`, `TestPlayerTracker`, `FunctionPlanFixture`, the c2me stubs under `common/src/test/java/com/ishland/c2me/`, and the shared helpers in `T/testsupport/`: `TestSources` (source text), `TestAsm` (ASM class, call and annotation lookups) and `TestUnsafe` (`Unsafe` and reflection). Use them instead of new private copies; a helper whose search, failure or parsing behaviour differs stays private.

## 10. `C/regions/` package index (grouped by topic)

Key files in `C/regions/`, grouped by topic. Each name is `C/regions/<Name>.java`.

- **Scheduler core:**
  - Scheduling and workers: `RegionScheduler`, `RegionWorkerPool`, `RegionWorkerThread`, `RegionizedServer`, `RegionizedTaskQueue`, `RegionTaskFanIn`, `RegionTickHooks`, `RegionTickingAccess`
  - Regions and grid: `Region`, `RegionState`, `RegionGrid`, `RegionKeyed`, `ChunkRegionKeyed`, `ThreadedRegionizer`, `ColorGate`, `EpochDomain`, `LevelAccess`
  - Guards and locks: `CrossRegionGuard`, `RegionAccessDetector`, `DetectorEpochHolder`, `FabroliaLocks`, `OwnerBusyException`, `RegionMainBlockingWaitGuard`, `CouplingGroups`, `CopperIslandClaims`, `CopperContainerFootprint`, `RemoteLinks` (containers a mod connects over a distance)
  - Fail-stop helpers: `FailStops` (shared failure merge and exact rethrow), `VanillaOutcome` (an exception of another mod that vanilla's caller handles)
  - Work that leaves its island: `IslandMainCall`, `IslandModCommands`, `ForeignEntityEffects`, `DistantItems`, `EntityStepReach`, `IslandServerTasks`
  - Work of other mods on Main: `ForeignMainWork`
- **Islands, time, metrics:**
  - Islands and clocks: `IslandRegistry`, `IslandTickUnit`, `IslandUnitAdmission`, `IslandClock`, `MainClock`, `BirthClock`, `RawGameTime`, `TemporalControl`
  - Order IDs and write landing: `OrderIds`, `OrderIdResolver`, `OrderSlotClock`, `DetectorOrderClock`, `LandingGate`, `HandedOver`
  - Unit continuations: `IslandWorkContext` (the state a coordinator suspended at its entity barrier takes to the worker that resumes it)
  - Views: `CompletedSimulationView`, `CompletedChunkLevels`
  - Metrics and logging: `IslandMetrics`, `TpsHud`, `TpsWindow`, `CarpetTpsLines`, `MainFallbackStats`, `ThrottledLog`
- **Entities:** `EntityTickLease`, `EntityBarrierWatchdog`, `EntityChunkGate`, `RegionalTickingCells`, `EntityResidencyAccess`, `AcceptedTickAccess`, `NavRecompute`, `VibrationDomains`, `WardenWarningClock`, `TimerClocks`, `RedstoneTorchHistory`
- **Tracking:** `IslandEntityTracking`, `IslandTrackedEntityAccess`, `IslandPendingPairing`, `TrackedEntityPassAccess`, `IslandPairingQueue`, `TrackingViewerPass`, `TrackerIndexChanges`, `TrackerTopologySnapshot`, `TrackingPublicationBinding`, `TrackingTopologyAdmissionGate`, `RegionTickingTrackerBind`, `VmpTrackerIndexApply`, `VmpTrackingFanoutGate`
- **Players:**
  - Player ticks and ownership: `AsyncIslandPlayerTicks`, `AsyncIslandPlayerAccess`, `AsyncIslandPlayerLifecycle`, `IslandPlayerTurnSession`, `PlayerTurnOwnership`, `PlayerTickOrder`, `PlayerObservation`, `RegionalPlayerEntityTicksV2`, `PlayerTickPhaseStamp`, `PlayerTickKnownModEnvelope`, `PlayerRemoteState` (open menu / block break left in another island), `ReconfigurationDeparture`
  - Movement: `PlayerMoveLockPolicy`, `PlayerMoveReadSnapshot`
  - Listeners and Carpet: `AsyncIslandListenerAccess`, `CarpetPlayerMutationRouter`, `FabroliaSenderPlayer`, `RideConnectionWindow` (a player riding a player)
- **Packets / connection:** `AsyncIslandPacketPolicy`, `AsyncIslandPacketContinuations`, `ConnectionOutbox`, `FabroliaConnectionEventLoop`, `PassiveConnectionLoops` (fake-player EmbeddedChannel queues, run by every Main pool fixed point)
- **Chunks:**
  - Delivery: `ChunkDelivery`, `ChunkDeliveryRecords`, `ChunkDeliveryCandidates`, `ChunkBatchAckReplay`, `FabroliaFullChunkPublisher`, `FabroliaChunkForgetPublisher`, `ChunkSendHooks`, `VanillaChunkSends`, `ChunkSendBody`
  - Chunk access and writes: `ChunkBridgeWait`, `ChunkWriteEnqueueFence`, `FabroliaWriteGen`, `WorkerChunkCache`, `C2meStrandHeal`, `RegionalHolderLookup`, `C2meHolderProbe`
  - Tickets: `TicketLockBind`
- **World passes:**
  - Scheduled ticks: `IslandScheduledTicks`, `ScheduledTickIslandAdmission`, `CausalScheduledTickIndex`, `FabroliaTickDomain`, `TickDomains`, `LevelTicksIslandAccess`
  - Tick inspection and repair: `TickInspector`
  - Block entities: `IslandBlockEntityTicks`, `FreshBlockEntities` (NeoForge and Balm `onLoad`), `NewlyTickingChunks` (the first tick in a chunk that starts ticking), `BlockEntityTickerAccess`, `BlockEntityTickerList`, `BlockEntityTickerPositionIndex`, `BlockEntitySleepDomains`, `BlockEntityIndexRetention`, `BoundedPendingQueue`, `HopperClockHeal`
  - Block events and updates: `IslandBlockEvents`, `BlockEventQueueAccess`, `IslandBlockUpdateAccess`, `GlobalBlockUpdateDrain`, `MainPacketBlockCorrections`, `BlockTickingPassAccess`
  - Chunk pass and spawning: `IslandChunkPassAccess`, `NaturalSpawnChunks`, `SpawnCapLanes`, `BlockTickPositions`
  - Light: `OwedLight`
  - Raids: `RaidIslandDispatch`, `RaidOwnership`, `RaidOwnerAccess`, `RaidRegistryAccess`
  - POI: `PoiPublicationFence`
- **Portals / cross-dim:** `NetherPortalTransfers`, `NetherSourceCohorts`, `NetherPortalPreparation`, `NetherPortalPlayerAccess`, `PortalBorderSnapshot`, `CrossDimArrivals`, `CrossDimLinks`, `CrossDimProjection`, `ArrivalReleaseRule`, `EndPlatformHandoff`, `EndArrivalSavedData`
- **Commands / functions:**
  - Commands and fences: `IslandCommands`, `EntityCommandProof`, `CommandShards`, `CommandState`, `CommandLevelOrder`, `ConsoleCommandFenceScope`, `RconCommandFenceScope`, `PlayerCommandFenceScope`, `ManagementRpcFence`, `LockCircle`
  - Function planning: `FunctionAnalyzer`, `FunctionPlanner`, `FunctionPlan`, `FunctionPlans`, `FunctionFootprint`, `FunctionFootprints`, `FunctionIR`, `FunctionLibraryAnalysisAccess`, `FunctionEffects`, `FunctionPredicateEffects`, `FunctionSelectorOptions`
  - Function execution: `FunctionPartition`, `FunctionPassMark`, `FunctionPlayerSnapshot`, `JoiningScores` (score changes during a login), `FunctionReadOnlyScoreAccess`, `RestingEntities`, `IslandFunctionHead`, `IslandFunctionScope`, `EnchantmentFunctionRouting`
- **Saves:** `IslandSaveGroup`

## 11. Compatibility

- Works with Lithium, C2ME, VMP, Carpet, ScalableLux and ServerCore; the integration
  mixins live in `C/mixin/c2me/`, `lithium/`, `vmp/`, `carpet/`, `servux/`.
  `MixinCanceller` drops Fabrolia's integration mixins when the mod is absent. An owner can also
  switch off single options of Lithium and VMP: a mixin that hooks or replaces something of theirs
  needs an entry in `LITHIUM_COMPANIONS`, or its own `OtherModOptions` question for VMP.
- Four causes are behind most problems with other mods. (1) A mod keeps plain state once per
  server. Every place that was reproduced has an entry in `C/compat/ModSharedState`; add new
  ones there instead of writing a mixin per mod. (2) Fabrolia replaces a vanilla method, so
  code a mod injects there never runs. Call the replaced method (or the injected member)
  instead of repeating its body where a mod is known to hook it. (3) A listener that vanilla
  calls on the server thread reaches beyond its island: `IslandMainCall` (§5) runs that call
  on Main at the same point of the tick. (4) Code that a mod runs on the server thread works on
  the world while islands tick: `ForeignMainWork` (§5) makes Main own what it touches. A new
  place where Main calls into mods needs a window there.
- Not compatible with Moonrise and Open Parties and Claims (`neoforge.mods.toml` and
  `fabric.mod.json` declare the conflicts).
- External mods compile against and reflect on these classes; renaming them breaks those
  builds or silently disables the integration: `regions.Region`, `RegionGrid`,
  `RegionScheduler`, `RegionTickHooks`, `RegionWorkerThread`, `SensorCandidateBridge`,
  `LocalCapBridge`, `ParallelProcessor.executor` / `pumpUntilDone`. `DistanceSortBridge`
  calls an optional external sorter by class name.
- A datapack function compiler that wraps `EntityLookup.add/remove` must keep composing
  with Fabrolia's `EntityLookupMixin`, which replaces those methods.
- Carpet spawn tracking uses shared, non-thread-safe counters in its `NaturalSpawner`
  hooks. Fabrolia rejects `/spawn tracking start` and `/spawn test` while parallel
  spawning or async islands are enabled, and stops running tracking on a mode change.

## 12. Known open items

- Main waits for running island units whenever it needs an island: Main-lane packets
  (including menu and sign use), listener ticks, function and
  command fences. Each wait lasts the rest of that island's unit, so Main TPS falls with
  the longest island unit. The serial entity pass can dominate dense units even
  with parallel calculations enabled. Overdue MAIN_SYNC work and overdue tracking publications
  no longer block Main: a standing service request (`RegionScheduler.MainSyncService`,
  `MainTrackingService`) stops the island at its next unit boundary instead, so a Main
  stall now also stops that island until Main reaches a safe point.
  `/fabrolia regions debug fallbacks` reports both sides (Main waits per caller, island
  stops per lane).
- The player order (`PlayerTickOrder`) bounds each wait at 50 ms (`PlayerTickOrder.WAIT_NANOS`),
  not each tick: one tick can hold several waits in series (the `#tick` head, the park, Main's connection
  tick, the landing). The park counts only its own time outside global-fence frames and outside stalls of
  the parked thread: a gap of more than 1 ms between two of its clock reads (`PARK_STALL_NANOS`;
  a GC or safepoint pause, or the OS did not run the thread) moves its deadline. A hard cap of 140 ms outside
  frames, stalls included (`PARK_WALL_CAP_NANOS`), still ends it (`d12PlayerParkCapTimeouts`),
  and it ends early, not as a timeout, when its island has no player left (`d12PlayerParkNoPlayers`). The
  cross-level order wait of inline command writes (`CommandLevelOrder`, 10 ms) excludes its stalls by the same
  rule, with a 100 ms cap (`CommandLevelOrder.STALL_NANOS`, `WALL_CAP_NANOS`). The
  other waits check the bound inside each step and start a routed body only before it, so a wait ends at most
  one routed body past its bound; a deferred observing body is looked at again at Main's next routed drain,
  at the latest at its bound (Main's wait for the next tick ends there,
  `MinecraftServerMixin.fabrolia$wakeAtDeferralBound`). After a bound
  the tick runs without the player order (counted: `d12PlayerParkTimeouts`, `d12ObsDeferTimeouts`, `d12HeadTimeouts`,
  `d12MainPlayerTimeouts`, `d12MainMoverTimeouts`, `d12LandTimeouts`, `d12CutTurnMisses`,
  `d12SkipTimeouts`, `d12SkipHandoffMisses`, `d12MainParkYieldTimeouts`). The first
  observing or moving command of an island after a quiet spell (60 s) is not anticipated: the players
  of that one tick do not wait for it. For an observer on a later level, an island with
  players that is no observer runs its players' `ServerPlayer.tick` after those commands, and an
  observer island runs its players' `doTick` before them. A plain-text message to every online player
  (`tellraw @a` and the other message commands with a bare `@a` target, whose components hold only text,
  translation, keybind and style keys and no `@`) is not ordered against the players' ticks
  (`PlayerObservation`); a message with a `selector`, `score` or `nbt` component is ordered like any
  command that observes a player.
- `schedule` inside a routed island body (command block, enchantment `run_function`, a
  function they call) counts from the island's tick, but its event is due no earlier than the
  TimerQueue's next run, and the queue dedupes `(id, time)`. When Main drains two island ticks
  of the same body within one W tick and the delay is no longer than the island's lag,
  `append` keeps one event and a `replace` that vanilla keeps postponing can fire. An island
  that is overloaded (`MainClock.OVERLOAD_LAG`) or runs on its own clock (rate, sprint) counts
  from W, with the same effect for any delay. Exact parity needs a timer queue in island time;
  per-tick datapack roots avoid it by staying Main-resident.
- The vanilla watchdog measures the tick schedule's backlog, not one tick: with Main below
  about 4 TPS for over a minute it kills the server.
- Cross-dimension coupling (`CrossDimLinks`, on by default) links an Overworld and a
  Nether island when their populated cells overlap under the 1:8 projection (plus 16
  Nether blocks of portal search reach); no portal has to exist. Couplings are connected
  groups, so a `rate` on one island applies to the whole group (the lower TPS wins).
  Limiting groups to actual portal pairs would need portal POI reads of island chunks.
- Held End-arrival cohorts are persisted in the destination's SavedData instead of
  bypassing the landing gate; keep this on save, scheduler stop and lazy dimension
  creation.
- Vanilla custom spawners (phantom, patrol, cat, wandering trader, village siege) run on
  Main and spawn into island chunks; their world-work tick (and each siege spawn) runs
  under the global fence. The siege village scan still reads island chunks from Main
  without a claim. Other mods' spawners run in a window of `ForeignMainWork`.
- A new chunk whose island is in a tick when the chunk starts to tick gets its first fluid flow and its
  neighbour shapes a tick or two later (`ChunkPostProcessing`); vanilla does that before the chunk is sent.
- A mob that dies in a loaded chunk without entity ticking keeps its body until a player comes
  near. Vanilla goes on counting it in the mob cap; Fabrolia does not
  (`ParallelSpawnHelper.fabrolia$deadCorpse`, lazy mob switches rely on it).
- An island that is `MainClock.OVERLOAD_LAG` (5) or more ticks behind Main repeats the ticks a player or an
  entity has had on the island or on Main it comes from. In the other direction, at any lag, one that comes
  from an island behind to one ahead loses the ticks between the two.
- The two halves of the tick of a player that Main ticks can swap: a rider's (or a dying player's) `doTick`
  of T comes before its entity tick of T when Main's connection tick is there ahead of the island's serial
  pass, which hands the vehicle's tick to Main (`RegionScheduler.tryTickRiddenTreeInOrder`). A trace shows
  it in 20 to 50 % of the ticks of a ride. Each half still runs once per tick, and the connection tick ends
  with the player back at its place, so places, distances, health, hunger and items are as in vanilla.
  Leaving the `doTick` to the landing would put it behind the console commands of the tick instead.
- Island tick functions run for a player on the death screen at Main's connection tick, later in
  the tick than in vanilla, and for an entity that rests in a freshly loaded chunk only once the
  chunk's cell has an island.
- A tick function's line whose command reads and changes the same global state for one entity after the
  other (a counter that hands out numbers, a flag that the first one sets) runs for the islands in the order
  in which they reach it. Each command runs as a whole and nothing is lost or counted twice, but entities of
  different islands get their numbers in another order than in vanilla, which takes the first loaded first. Leaving
  such roots on Main (`FunctionFootprints.RootLine.dependsOnItself`) would take the island run from every pack
  that numbers its entities, in every tick.
- A command block of the Nether or the End whose command needs Main runs it before the islands of the Overworld do
  the same tick: it finds what they left one tick earlier. Vanilla has ticked the whole Overworld by then. What an
  island has already left is in order (`HandedOver.precedes`); a wait for every island of the earlier levels would
  make Main stand still at every such command.
- The planner does not name every side effect of a line: later lines of the same function see the drops, scores
  and rewards of a mob that a line kills on another island, and the passengers of an entity it teleports, one tick
  later. More roots on Main would cost more than this tick.
- A tick function in the command-state window (`CommandState.runMainWindow`) and a command block that runs inline on
  its island (`tryIslandInline`) do not wait for what an island has left to Main (`HandedOver`): the rewards and
  scores of a pearl that lands or of a statistic that counts there show one tick later. Routed commands wait
  (`IslandCommands.settleBefore`).
- A tamed wolf that ticks before its owner on another clock sees the owner's last hit one tick late.
- The trades of a villager stay empty if the player clicks it in the tick in which they were teleported away from an
  open menu (`PlayerRemoteState.opensLater`: vanilla sends the offers right after opening). Only a modified client
  can click with an open menu.
- A damage or pose stamp that a function writes at an island's head can be one tick ahead: inside a routed body
  Main's `getGameTime()` stays the world's.
- Two islands that grow together in the middle of a tick can give one of the two areas a second tick or none
  (1 of 319 merges by flying players). A wait before every merge would cost Main more than that tick.
- An exception of a mod in Fabric's `EntityTrackingEvents.START_TRACKING` stops the server; vanilla disconnects
  the player. The pairing it interrupts is half committed at that point (`IslandEntityTracking`).
- Main stands still longer than in vanilla when very many chunks unload in one tick: 18,000 chunks take about
  6 s, vanilla 0 to 2.5 s. One player with view distance 16 who jumps between two places does not reach that.
- The packet handler of another mod on Main does not take the island of the sender (`ForeignMainWork.runPacket`):
  the sender does not tick meanwhile, but a mob of that island can hit them. If they die while the handler changes
  their items, an item can be dropped and kept. A claim would make Main wait for the island at every packet of
  every mod (voice chat, maps, minimaps).
- A mod that changes the stack of a distant player in place (`getItem(slot).shrink(1)`), or their ender chest,
  from its island is not seen by `DistantItems`, which knows only calls that set a slot.
- The inventory of a horse, a donkey or a llama is a `SimpleContainer` that does not know whose it is, so
  `ForeignMainWork` does not see another mod's code on Main that moves items there.
- `ForeignMainWork` can claim an island while the mod has an item transaction of its loader open, and Main runs
  routed bodies of other islands while it waits for the claim. A routed body that opens an outer transaction
  itself then fails, which stops the server. It takes a mod that reaches a second island inside one transaction
  and such a body in the same moment; no run has shown it. Not running the bodies could leave both waiting.
- Maps in item frames read the inventory and equipment of players ticking on another
  island: a documented residual risk (a stale or torn item read); restricting it would
  lose vanilla map updates.
- A sculk shrieker warns the owner of a projectile that reached it wherever that player
  ticks (warden switches rely on it), so it writes the `WardenSpawnTracker` of a player on
  another island. Each tracker operation is atomic under the tracker's monitor, and the
  warning cooldown is measured in the clock of the shrieker that armed it
  (`WardenWarningClock`); routing the write to the player's owner would delay the answer the
  shrieker needs in its tick.
- Absolute timers in entities and block entities (trial spawner, neutral-mob anger, villager
  sleep/work/restock/gossip, brain behaviour ends and schedule check, camel pose, copper golem
  weathering, armor stand double hit, bell, the last hit; of players also the hits of their spear and the
  shoulder parrot)
  are kept in the clock of their basis (`TimerClocks`): saves write them in W (also from an
  island ahead of W), loads read W, a region domain change moves them with its scheduled
  ticks, and an entity tick moves them to the clock the thread reads. Goal, navigation and
  behaviour throttles in fields (melee check, path recompute, patrol, bee validation,
  farmer/sleep/breeding behaviours) move the same way (`TimerClocksGoalWiringTest`).
  Throttles in vanilla lambdas are out of reach: AcquirePoi, SetClosestHomeAsWalkTarget, the
  villager strolls (StrollToPoi, StrollToPoiList, StrollAroundPoi) and the raider banner cache
  heal future residue instead. A retired island in a basis reads as its
  final L plus the wall time since it retired. Chunk tickets of an island that is behind count
  down once per island tick (`TicketStorageMixin`); only an island that has not advanced for
  6000 wall ticks falls back to wall cadence. There is no extra lease for portal-active
  entities, so a portal loader keeps its area exactly as long as vanilla. A loading ticket that
  asks for a full chunk and may not expire while unloaded does not age while that chunk's
  full-chunk future is pending (`IslandTicketSteps.waitsForLoad`): vanilla's holder is not ready
  for saving mid-load, C2ME's is between two status steps, so a one-tick `SPAWN_SEARCH` ticket
  expired in a catch-up burst of Main and the joining player was dropped. A no-op under vanilla's
  chunk system; under C2ME the wait ends, since C2ME loads a holder at full level without a request.
- `ContainerQueryOwners` tracks transport reads per level instance and position. Nested reads on the same
  thread call vanilla. Competing reads of the same address by different threads still use the historical
  busy fallback; island claims alone do not exclude concurrent global work.
- Lithium's `mixin.entity.framed_maps` never prunes players who left from
  `MapItemSavedData.carriedByPlayers` of maps in item frames (a Lithium leak that also
  happens without Fabrolia; workaround `mixin.entity.framed_maps=false`). Fabrolia does
  not override it.
- Claim forensics report one acquisition held outside any claim body for at least 1 s
  (`RETAINED CLAIM`); a report is a real retention. `currentRegion` is a lock-routing
  field: set it only where a task really runs in that region, not to feed a diagnostic.
- `Long2ObjectConcurrentHashMap.get` is a top worker self-time frame (about half of it
  Lithium's per-block-entity `areEntitiesLoaded`). The cost is memory latency per lookup;
  a primitive map alone measured only 5–25 % faster with a warm cache.
- `IslandEntityTracking.flush` runs at the unit tail, so entity packets lead the block
  updates of the same changes by one island tick (block updates flush at step 7 before
  block events so client piston pushes are not cut short). Players whose packets fall back
  to Main (`AsyncIslandPlayerTicks.drainMainIngress`) can be rejected and teleported by
  `handleMovePlayer` more often on piston/slime lifts than in vanilla.

### Performance options not taken

Each one was weighed against the owner's two conditions for additions: farms and other
player builds must behave exactly as in vanilla, and a server must keep working when
Fabrolia is removed (no new saved state vanilla cannot read). Decide with the data of
`/fabrolia regions debug fallbacks` (Main waits per caller, island stops, handoffs and
fences per cause) on production, then prove the change against vanilla
(`tools/stability/`, and for farms an A/B run with a real protocol client, §3).

| Option | Pro | Contra | Deciding data |
|---|---|---|---|
| PvP hit, player interaction and rod reel-in without the all-island fence (`AsyncIslandPacketPolicy.requiresMainInteraction`, `PlayerInteractionOwnerMixin`) | Every hit on a player currently costs one unbudgeted fence over every island of every level plus a session handoff. | An A5 target can tick on a visited island that is not its chunk owner, so holding the two players' chunk owners does not prove authority over both players. | HANDOFFS `interaction`, FENCES `ordered interaction packet` |
| Held map at an island edge without the fence (`MapItemUpdates`) | One fence plus one handoff per tick per such player. | The pixel pass can read chunks of several islands and unowned chunks; the same multi-claim problem as above. | HANDOFFS `packet MainContinuationPacket`, FENCES `map update` |
| Autosave per island (`MinecraftServerMixin.fabrolia$quiesceIslandsForServerSave`) | `saveAllChunks` stops every island for its whole duration; islands catch the lost ticks up in a burst after it. | Changes the save-fence shape, `SaveDurability` and the End-arrival SavedData (`EndArrivalSavedData`); every save path needs an audit. The chunk format stays vanilla. | FENCE_WAITS hold time of the save caller |
| Autosave interval (ServerCore, operations) | Fewer all-island save fences. | More data lost after a crash; the owner's call. | same |
| Other block interactions and pick-block on the island | Reduces Main-ingress waits. | Menus, signs and operator blocks need their own ownership rules. `IslandBlockUse` admits vanilla placements, local redstone controls and their hooks on a loaded, owned ring. `-Dfabrolia.islandBlockUse=false` keeps block use on Main. | HANDOFFS per packet class, CLAIM_WAITS |
| Riders on their island (`AsyncIslandPlayerTicks` eligibility) | Every riding player takes the Main fallback each tick. | AFK spots in boats and minecarts at farms; the rider's tick point moves. Farm risk. | FALLBACKS `riding` |
| Dragon fight in the owner's unit head (`DragonFightTickMixin`) | No blocking `mainClaim` per End tick. | `EndDragonFight.tick` moves relative to other End work; Enderman farms on the main island. Farm risk. | CLAIM_WAITS of the dragon caller |
| Concurrent entity bodies within an island | More workers in dense units. | Color-gate waves change the order of entity interactions. Rejected. | – |
| Narrower function remainder claim (`IslandFunctionHead`) | A remainder whose members stand in unowned chunks would need no fence at all. | Unproven that the global lane is idle there and that a partitioned body never reaches into a neighbouring island's halo. | `/fabrolia functions plan` |
| "Global data only" function verdict (`FunctionPlanner`) | Scoreboard timers without an entity fan-out would leave the fence. | Island bodies read fake-player scores at the same time; needs a scoreboard concurrency proof. | `/fabrolia functions plan` |
| Targeted instead of class-wide fastutil synchronization (`FastUtilSynchronizeMixin`, `SynchronisePlugin`) | Every method of 13 fastutil classes takes a monitor, for every instance. | It applies on Fabric, except to a class that another mod loads before mixins apply, and not on NeoForge; removing it needs proof for every shared instance. | startup check of `Modifier.isSynchronized` per loader |
| Small per-tick copies and sorts (`RegionWorkerPool.workerLoop` locks, island cost sort in `RegionizedServer`, block-entity cell sort in `IslandBlockEntityTicks`, `IslandScheduledTicks.scheduledChunksInCell`) | Fewer allocations. | Microseconds per tick; the scheduled-tick sort preserves the vanilla encounter order. No measurable gain. | – |
| `PearlTrace` opt-in | Less work on anomaly paths. | Records only anomalies; the pearl trace is a deliberate always-on choice. | – |

## 13. Git, commits and README

- `main` is the release branch. Work on a topic branch and merge into `main`. The rules for pull
  requests are in `CONTRIBUTING.md`.
- Commit messages: imperative summary; prefix with the area or an issue id when there is
  one (`fix(A-12): ...`). No AI attribution, co-author trailers or generated-by notes.
- Code comments are in English.
- Upstream is AxalotLDev/Async; this fork is DUzzL/fabrolia.
- `README.md` is version-independent: no Fabrolia, Minecraft, loader or mod version
  numbers, no release-state labels and no benchmark figures or charts. It describes what
  Fabrolia does, how to install and use it, its commands and config keys, and how to
  build. Versions belong in `gradle.properties` and the release notes. When a command or
  config key changes, update the README tables in the same commit.
