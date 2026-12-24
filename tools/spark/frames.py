#!/usr/bin/env python3
"""frames.py PROFILE... — per thread group, inclusive ms per wall second (all windows) of target frames.
frames.py --crowd PROFILE... — crowd work, waits, self time and callers by thread group."""
import re
import sys
from collections import defaultdict
from dataclasses import dataclass
from pathlib import Path
sys.path.insert(0, str(Path(__file__).resolve().parent))
import core  # noqa: E402

WORKER = ['net.minecraft.server.level.ServerChunkCache.getChunk',
          'net.minecraft.world.level.Level.getChunk',
          'shortcutGetChunk',
          'fabrolia$workerChunkCacheLookup',
          'net.minecraft.world.entity.item.ItemEntity.tick',
          'net.minecraft.world.level.Level.getBlockState',
          'com.axalotl.fabrolia.common.regions.IslandTickUnit.runCoordinated',
          'com.axalotl.fabrolia.common.regions.IslandEntityTracking.flush',
          'com.axalotl.fabrolia.common.regions.IslandEntityTracking.publishCurrent',
          'net.minecraft.server.level.ServerLevel.tickNonPassenger',
          'net.minecraft.server.level.ServerChunkCache.fabrolia$tickIslandChunks',
          'eventFdWrite',
          'net.minecraft.network.Connection.send',
          'com.axalotl.fabrolia.api.fastutil.Long2ObjectConcurrentHashMap.get',
          'com.axalotl.fabrolia.common.regions.IslandTickUnit.awaitEntityBarrier',
          'com.axalotl.fabrolia.common.regions.RegionizedServer.tickOwned',
          'com.axalotl.fabrolia.common.regions.RegionizedServer.tickIslandEntitiesInVanillaOrder',
          'net.minecraft.world.level.entity.EntityTickList.fabrolia$snapshotEntities',
          'com.axalotl.fabrolia.common.regions.IslandBlockEvents.runIslandEventsEntered']
MAIN = ['net.minecraft.server.MinecraftServer.tickServer',
        'net.minecraft.server.level.ServerChunkCache.trackerOnMain',
        'com.axalotl.fabrolia.common.regions.IslandCommands.quiesceAllExcept',
        'com.axalotl.fabrolia.common.regions.IslandCommands.mainClaim',
        'eventFdWrite',
        'com.axalotl.fabrolia.common.regions.RegionizedServer.tickGlobalEntitiesInVanillaOrder',
        'net.minecraft.world.level.entity.EntityTickList.fabrolia$snapshotEntities']

REGIONS = 'com.axalotl.fabrolia.common.regions.'
CROWD = REGIONS + 'crowd.'
WINDOW = CROWD + 'CrowdWindow'
CROWD_TARGETS = {
    'MinecraftServer.tickServer': ('net.minecraft.server.MinecraftServer.tickServer',),
    'MinecraftServer.waitUntilNextTick': ('net.minecraft.server.MinecraftServer.waitUntilNextTick',),
    'IslandCommands.quiesceAllExcept': (REGIONS + 'IslandCommands.quiesceAllExcept',),
    'IslandCommands.mainClaim': (REGIONS + 'IslandCommands.mainClaim',),
    'PlayerTickOrder.beforeMainHead': (REGIONS + 'PlayerTickOrder.beforeMainHead',),
    'PlayerTickOrder.beforeConnections': (REGIONS + 'PlayerTickOrder.beforeConnections',),
    'ServerFunctionManager.tick': ('net.minecraft.server.ServerFunctionManager.tick',),
    'EntitySelector.findEntities': ('net.minecraft.commands.arguments.selector.EntitySelector.findEntities',),
    'ServerLevel.getEntities': ('net.minecraft.server.level.ServerLevel.getEntities',),
    'IslandTickUnit.awaitEntityBarrier': (REGIONS + 'IslandTickUnit.awaitEntityBarrier',),
    'RegionizedServer.tickIslandEntitiesInVanillaOrder': (REGIONS + 'RegionizedServer.tickIslandEntitiesInVanillaOrder',),
    'RegionWorkerPool.parkIdleWorker': (REGIONS + 'RegionWorkerPool.parkIdleWorker',),
    'Crowd phase + participants': (REGIONS + 'RegionizedServer.tickCrowd', CROWD + 'CrowdPhase.run',
                                   WINDOW + '.helpUntilClosed', WINDOW + '.runNodes'),
    'ContactPlan': (CROWD + 'ContactPlan.*',),
    'Crowd body execution': (REGIONS + 'RegionWorkerThread.enterCrowdBody',),
    'CrowdWindow.runNodes': (WINDOW + '.runNodes',),
    'CrowdWindow.pause': (WINDOW + '.pause',),
    'CrowdWindow.requestExclusive': (WINDOW + '.requestExclusive',),
    'CrowdWindow.wakeParked': (WINDOW + '.wakeParked',),
    'CrowdWindow.unpark': (WINDOW + '.unpark',),
    'Crowd exclusive awaits': (WINDOW + '.awaitExclusive', WINDOW + '.awaitCoordinatorHop'),
    'Crowd exclusive execution': (WINDOW + '.runExclusive', CROWD + 'CrowdPhase$Body.runExclusive'),
    'Brain (all methods)': ('net.minecraft.world.entity.ai.Brain.*',),
    'NearestLivingEntitySensor.doTick': ('net.minecraft.world.entity.ai.sensing.NearestLivingEntitySensor.doTick',),
    'FastBitRadixSort': ('com.axalotl.fabrolia.common.parallelised.utils.FastBitRadixSort.*',),
    'Level.getEntities': ('net.minecraft.world.level.Level.getEntities',),
}
CALLER_TARGETS = (
    'IslandCommands.quiesceAllExcept', 'IslandCommands.mainClaim', 'IslandTickUnit.awaitEntityBarrier',
    'CrowdWindow.pause', 'CrowdWindow.requestExclusive', 'Brain (all methods)', 'Level.getEntities',
    'CrowdWindow.unpark', 'ServerLevel.getEntities', 'PlayerTickOrder.beforeMainHead',
)
TARGETS_BY_CLASS = defaultdict(lambda: defaultdict(list))
for target, selectors in CROWD_TARGETS.items():
    for selector in selectors:
        cls, method = selector.rsplit('.', 1)
        TARGETS_BY_CLASS[cls][method].append(target)


def match(label, t):
    name = label.split('(')[0]
    return name == t if t.count('.') > 2 else t in label


def retained_seconds(a):
    # Spark's first/last windows may cover only part of a minute, and long
    # profiles may retain only their tail. Normalize by captured duration,
    # not 60 s/bucket.
    return sum(max(0, min(a.md.end_time, a.window_start(k) + a.window_duration(k))
                      - max(a.md.start_time, a.window_start(k)))
               for k in range(len(a.window_ids))) / 1000.0


def legacy_report(a, path, secs):
    for group, targets, pred in (('Region-Worker', WORKER, lambda n: 'Region-Worker' in n),
                                 ('Server thread', MAIN, lambda n: n == 'Server thread')):
        incl = defaultdict(float)
        running = 0.0
        for ta in a.threads:
            if not pred(ta.name):
                continue
            running += sum(a.state_windows(ta)[core.RUNNING])
            for e in a.method_inclusive(ta, with_windows=True):
                for t in targets:
                    if match(e['label'], t):
                        incl[t] += sum(e['w'])
        ticks = a.norm_ticks
        running_per_tick = f'{running / ticks:.2f} ms/tick' if ticks else 'ms/tick unavailable'
        print(f'== {Path(path).parts[-5] if len(Path(path).parts) > 5 else path} [{group}] windows={len(a.window_ids)} '
              f'seconds={secs:.3f} running {running / secs:.1f} ms/s ({running_per_tick})')
        for t in targets:
            per_tick = f'{incl[t] / ticks:8.2f} ms/tick' if ticks else 'ms/tick unavailable'
            print(f'{incl[t] / secs:9.1f} ms/s {per_tick}  {t}')


@dataclass
class FrameWeight:
    incl: float = 0.0
    self_ms: float = 0.0
    wait: float = 0.0
    unknown: float = 0.0

    @property
    def work(self):
        return max(0.0, self.incl - self.wait - self.unknown)


def caller_chain(ta, i):
    chain = []
    i = ta.parent[i]
    while i != -1 and len(chain) < 5:
        node = ta.pool[i]
        if (not core.is_jdk(node.class_name) and not core.is_native(node.class_name)
                and '$$Lambda' not in node.class_name
                and not node.method_name.startswith(('lambda$', 'mixinextras$bridge', '$wrapped$'))):
            chain.append(core.frame_label(node))
        i = ta.parent[i]
    return tuple(chain)


UNKNOWN = {'[unknown]', 'unknown', 'no_Java_frame', 'not_walkable_Java', 'not_walkable_not_Java',
           'unknown_Java', 'unknown_not_Java', 'GC_active', 'deopt', 'thread_exit'}


def collect_crowd(ta, rows, callers, total):
    """Attribute each stack once per target, even under nested target frames."""
    active = set()
    stack = [(r, False, None) for r in ta.root_refs]
    while stack:
        i, paused, leaving = stack.pop()
        if leaving is not None:
            active.difference_update(leaving)
            continue

        node = ta.pool[i]
        methods = TARGETS_BY_CLASS.get(node.class_name)
        if methods:
            method = node.method_name
            targets = methods.get(method, methods.get('*', ()))
            added = []
            for target in targets:
                row = rows[target]
                row.self_ms += ta.excl[i]
                if target not in active:
                    added.append(target)
                    row.incl += ta.total[i]
                    if target in callers and ta.total[i] > 0:
                        callers[target][caller_chain(ta, i)] += ta.total[i]
            if added:
                active.update(added)
                stack.append((i, paused, added))

        # In this scheduler pause() is a logical wait even before the park.
        paused = paused or (node.class_name == WINDOW and node.method_name == 'pause')
        if paused or ta.state[i] != core.RUNNING:
            total.wait += ta.excl[i]
            for target in active:
                rows[target].wait += ta.excl[i]
        elif node.class_name in UNKNOWN or node.method_name in UNKNOWN:
            total.unknown += ta.excl[i]
            for target in active:
                rows[target].unknown += ta.excl[i]
        stack.extend((r, paused, None) for r in node.children_refs)


def crowd_report(a, path, secs, complete):
    # Don't discard zero-tick windows: a stall is part of the measured wall time.
    ticks = a.norm_ticks if complete else 0
    if not a.is_pruned() and (a.ticked or not complete):
        ticks = a.norm_ticks if a.ticked else a.md.number_of_ticks
    elif a.ticked:
        ticks = 0  # The included-tick counter covers the full recording, not its retained tail.

    print(f'== {path} windows={len(a.window_ids)} seconds={secs:.3f} ticks={ticks or "unavailable"}')
    if not any(t.grand_total for t in a.threads):
        print('No stack samples in this capture.')
        return
    if a.md.data_aggregator.thread_grouper == 2:
        print('Merged thread stacks: capture by pool or name to separate server and workers.')
        return
    if a.ticked:
        print('Filtered capture: ms/s counts selected samples over the capture; ms/tick uses included ticks only.')
    print('Sampled thread ms/s (summed across threads). Work excludes recognized waits and unknown frames; '
          'not measured CPU time. Wait includes CrowdWindow.pause spins.')
    print('Inclusive rows can overlap; self is exclusive frame weight. '
          'Caller weights are sampled, not elapsed critical-path time.')
    for group, pred in (('Server thread', lambda n: n == 'Server thread'),
                        ('Fabrolia-Region-Worker', lambda n: n == 'Fabrolia-Region-Worker'
                         or n.startswith(('Fabrolia-Region-Worker-', 'Fabrolia-Region-Worker (x')))):
        rows = defaultdict(FrameWeight)
        callers = {target: defaultdict(float) for target in CALLER_TARGETS}
        total = FrameWeight()
        count = 0
        for ta in a.threads:
            if pred(ta.name):
                size = re.search(r' \(x(\d+)\)$', ta.name)
                count += int(size[1]) if size else 1
                total.incl += ta.grand_total
                collect_crowd(ta, rows, callers, total)

        print(f'-- {group}')
        if not count:
            print('   no matching threads sampled')
            continue
        print(f'   sampled {total.incl / 1000:.2f} thread-s; nominal span {secs * count:.2f} thread-s '
              '(not a loss estimate)')
        print(f'   all stacks: work {total.work / secs:.1f} ms/s, wait {total.wait / secs:.1f} ms/s, '
              f'unknown {total.unknown / secs:.1f} ms/s')
        print('      incl      self      work      wait   unknown  incl ms/tick  frame')
        for target in CROWD_TARGETS:
            row = rows.get(target)
            if row is None or row.incl <= 0:
                continue
            per_tick = f'{row.incl / ticks:.2f}' if ticks else '—'
            print(f'{row.incl / secs:10.1f}{row.self_ms / secs:10.1f}{row.work / secs:10.1f}'
                  f'{row.wait / secs:10.1f}{row.unknown / secs:10.1f}{per_tick:>14}  {target}')

        for target, weights in callers.items():
            if weights:
                print(f'   {target} callers (top 5, inclusive ms/s):')
                for chain, weight in sorted(weights.items(), key=lambda item: (-item[1], item[0]))[:5]:
                    label = ' <- '.join('.'.join(frame.rsplit('.', 2)[-2:]) for frame in chain)
                    print(f'{weight / secs:10.1f}  {label or "(no application caller sampled)"}')


def main(args):
    crowd = bool(args and args[0] == '--crowd')
    paths = args[1:] if crowd else args
    if not paths or paths[0] in ('-h', '--help'):
        sys.exit(__doc__)

    for path in paths:
        a = core.Analysis(core.load(path), path)
        elapsed = a.md.end_time - a.md.start_time
        complete = bool(a.window_stats) and all(s and s.start_time and s.duration for s in a.window_stats)
        # Prefer actual window durations over start/stop overhead on short captures.
        secs = elapsed / 1000.0 if crowd and not complete and 0 < elapsed <= core.WINDOW_MS else retained_seconds(a)
        if secs <= 0:
            raise ValueError(f'{path}: no retained capture duration')
        if crowd:
            if a.md.sampler_mode != 0:
                raise ValueError(f'{path}: --crowd requires an execution profile')
            crowd_report(a, path, secs, complete)
        else:
            legacy_report(a, path, secs)


if __name__ == '__main__':
    main(sys.argv[1:])
