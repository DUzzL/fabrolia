"""One RCON owner per world. Only explicitly compatible sites share a clock."""

import importlib
from contextlib import ExitStack

from load import heartbeat
from server import check


CIRCUITS = ('redstone', 'bulbs', 'piston_edges', 'sticky_blocks', 'torch_burnout',
            'vibrations', 'crafter', 'rail_signal', 'redstone_inputs', 'tnt_chain',
            'tnt_dispenser', 'transfers')
LIVE = ('tnt_flight', 'boss_duel')


def group_cases(names, isolated=False):
    # Never split a world across shards or add unrequested tests to warm it up.
    remaining = set(names)
    groups = []
    if not isolated:
        for sites in (LIVE, CIRCUITS):
            batch = tuple(name for name in sites if name in remaining)
            if batch:
                groups.append(batch)
                remaining.difference_update(batch)
    groups.extend((name,) for name in names if name in remaining)
    return groups


def world_name(names):
    if len(names) == 1:
        return names[0]
    return '_live' if names[0] in LIVE else '_circuits'


def _circuits(s, cases):
    # Every generator first prepares loaded chunks and yields 0. No script
    # may advance time while a neighbour still has work for the current tick.
    with ExitStack() as stack:
        ready = {}
        for name, module in cases.items():
            s.current = name
            task = module.stages(s)
            stack.callback(task.close)
            check(next(task) == 0, f'{name}: missing preparation barrier')
            ready[name] = task
        s.current = None
        charges = [m.TNT_AREA for m in cases.values() if hasattr(m, 'TNT_AREA')]
        s.cmd('tick freeze')
        try:
            start = s.ticks()
            due = dict.fromkeys(ready, start)
            now = start
            while due:
                for name, task in ready.items():
                    if due.get(name) != now:
                        continue
                    s.current = name
                    s.note('resume', tick=now, elapsed=now - start)
                    try:
                        delay = next(task)
                    except StopIteration:
                        del due[name]
                    else:
                        check(type(delay) is int and delay > 0, f'{name}: invalid step {delay}')
                        due[name] = now + delay
                s.current = None
                if charges:
                    # Local blast checks must not hide an extra TNT outside both sites.
                    check(s.count('type=tnt') == sum(s.count(area) for area in charges),
                          f'Unaccounted TNT outside blast sites at tick {now}')
                if due:
                    target = min(due.values())
                    s.step(target - now)
                    now = target
                check(s.ticks() == now, f'Frozen world advanced outside coordinator at {now}')
        finally:
            s.cmd('tick unfreeze')


def _live(s, cases):
    # Only the player slice changes here. The world's live functions continue
    # running during every other site's checks, even when RCON is busy.
    roster = s.names
    intervals = {}
    seats = {}
    offset = 0
    for name, module in cases.items():
        seats[name] = roster[offset:offset + module.CLIENTS]
        offset += module.CLIENTS
    try:
        for phase in ('prepare', 'start', 'finish'):
            for name, module in cases.items():
                s.current = name
                s.names = seats[name]
                s.note('live-phase', phase=phase, tick=s.ticks(), players=s.names)
                result = getattr(module, phase)(s)
                if phase == 'finish':
                    intervals[name] = result
            if phase == 'prepare' and len(cases) > 1 and s.profile != 'vanilla':
                s.current = None

                def separate_islands():
                    clocks = s.clocks()
                    if not all(player in clocks for player in roster):
                        return None
                    flight, duel = ({clocks[player][0] for player in seats[site]} for site in LIVE)
                    return clocks if flight.isdisjoint(duel) else None

                owners = s.until(separate_islands, 'Flight and boss players did not settle on separate islands')
                s.note('live-islands', owners=owners)
        if len(intervals) > 1:
            s.current = None
            start = max(start for start, _ in intervals.values())
            end = min(end for _, end in intervals.values())
            s.note('live-overlap', intervals=intervals, ticks=end - start)
            check(start < end, f'Live scenarios did not overlap: {intervals}')
    finally:
        s.names = roster


class World:
    def __init__(self, names, *, load=False):
        self.cases = {name: importlib.import_module('cases.' + name) for name in names}
        self.CLIENTS = sum(getattr(m, 'CLIENTS', 0) for m in self.cases.values())
        self.TERRAIN, = {getattr(m, 'TERRAIN', 'flat') for m in self.cases.values()}
        self.PACK = {}
        for module in self.cases.values():
            for path, text in getattr(module, 'PACK', {}).items():
                check(path not in self.PACK, f'Conflicting world functions: {path}')
                self.PACK[path] = text
        if load:
            heartbeat(self.PACK)

    def run(self, s):
        names = self.cases.keys()
        if names <= set(CIRCUITS):
            _circuits(s, self.cases)
        elif names <= set(LIVE):
            _live(s, self.cases)
        else:
            # Restarts, cold admissions, gamerules and roster changes own a JVM.
            (s.current, module), = self.cases.items()
            module.run(s)
        s.current = None
