"""Seeded live workload and an out-of-process tick watchdog for the load cases."""

from collections import deque
import json
import math
import os
from random import Random
import re
import signal
import subprocess
import time

from server import COMMAND_ERROR, canonical, check

HEARTBEAT = '[stability] load tick'
HEARTBEAT_LINE = HEARTBEAT.encode()
TICK_TAG = 'data/minecraft/tags/function/tick.json'


def heartbeat(pack):
    tag = json.loads(pack.get(TICK_TAG, '{"values":[]}'))
    tag['values'].append('stability_load:heartbeat')
    pack[TICK_TAG] = json.dumps(tag)
    pack['data/stability_load/function/heartbeat.mcfunction'] = f'''\
scoreboard players add #heartbeat load_heartbeat 1
execute if score #heartbeat load_heartbeat matches 20.. run say {HEARTBEAT}
execute if score #heartbeat load_heartbeat matches 20.. run scoreboard players set #heartbeat load_heartbeat 0
'''


def schedule(s, seconds_per_cycle, minimum=1):
    # A fixed number of complete cycles, independent of server speed and startup.
    # The runner also has a separate wall-clock deadline.
    seed = s.settings['seed']
    count = max(minimum, math.ceil(s.settings['minutes'] * 60 / seconds_per_cycle))
    s.note('load-plan', seed=seed, cycles=count)
    return Random(f'{seed}:{s.current}'), range(count)


def in_dim(s, dimension, command):
    return s.cmd(f'execute in minecraft:{dimension} run {command}')


def force(s, dimension, x1, z1, x2=None, z2=None):
    x2 = x1 if x2 is None else x2
    z2 = z1 if z2 is None else z2
    bounds = f'{x1} {z1} {x2} {z2}'
    reply = in_dim(s, dimension, f'forceload add {bounds}')
    check(reply.startswith(('Marked ', 'No chunks were marked')), reply)
    for z in range(z1 // 16, z2 // 16 + 1):
        row = ' '.join(f'if loaded {x*16} 80 {z*16}' for x in range(x1 // 16, x2 // 16 + 1))
        s._until_io(lambda: s.test(f'in minecraft:{dimension} {row}'), f'{dimension} not loaded: {row}', 40)
    return bounds


def all_true(s, conditions):
    """One `execute` test for many `if` conditions, split where it outgrows an RCON request."""
    chunk, size = [], 0
    for condition in conditions:
        if chunk and size + len(condition) > 1300:
            if not s.test(' '.join(chunk)):
                return False
            chunk, size = [], 0
        chunk.append(condition)
        size += len(condition) + 1
    return s.test(' '.join(chunk))


def expect(s, conditions, what, seconds=15, tally=None):
    """Wait until every condition holds; name the ones that never did."""
    def holds():
        if tally:
            s.cmd(f'function {tally}')
        return all_true(s, conditions)
    try:
        s.until(holds, what, seconds)
    except AssertionError as exc:
        failed = [c for c in conditions if not s.test(c)][:10]
        for i, condition in enumerate(failed):
            if score := re.match(r'if score (\S+) (\S+) ', condition):
                failed[i] += f' [is: {s.cmd(f"scoreboard players get {score[1]} {score[2]}")}]'
        where = [f'{name} at {s.data(f"entity {name}", "Pos")} in {s.data(f"entity {name}", "Dimension")}'
                 for name in sorted(set(re.findall(r'\bWire\d{3}\b', ' '.join(failed))))]
        raise AssertionError(f'{what}: never held: {failed}; {where}') from exc


class Islands:
    """The merges and splits the island registry really did; vanilla has none."""

    def __init__(self):
        self.events = set()

    def sample(self, s):
        if s.profile != 'vanilla':
            reply = s.cmd('fabrolia regions debug islandsraw')
            self.events.update(re.findall(r'\[t=(\d+)\] (MERGE|SPLIT) #(\d+) (\[[^\]]*\])', reply))

    def counts(self):
        return {kind.lower() + 's': sum(event[1] == kind for event in self.events) for kind in ('MERGE', 'SPLIT')}


def finish_load(s, done, minimum, **measured):
    """Report what the run really did and fail a run in which too little happened.

    `done` follows from the seed and is compared with vanilla; `measured` depends on timing."""
    s.note('load-report', done=done, minimum=minimum, **measured)
    (s.output / f'activity-{s.current}.json').write_text(canonical({**done, **measured}) + '\n')
    s.observe('activity', done)
    short = {name: (done.get(name, measured.get(name, 0)), n) for name, n in minimum.items()
             if done.get(name, measured.get(name, 0)) < n}
    check(not short, f'Too little happened (did, required): {short}')
    bad = [line for line in s.log.read_text(errors='replace').splitlines() if COMMAND_ERROR.search(line)]
    check(not bad, f'A command failed: {bad[:3]}')


class TickWatch:
    """Tail tick receipts from outside the worker, even when its RCON call is blocked."""

    def __init__(self, out, stall_seconds):
        self.out = out
        self.stall_seconds = stall_seconds
        self.boot = 0
        self.offset = 0
        self.last_progress = None
        self.tick_lines = 0

    def stalled(self, now):
        next_log = self.out / f'server-{self.boot + 1}.log'
        if next_log.is_file():
            self.boot += 1
            self.offset = 0
            self.last_progress = None
        current = self.out / f'server-{self.boot}.log'
        if not self.boot:
            return None
        with current.open('rb') as log:
            log.seek(self.offset)
            while line := log.readline():
                if not line.endswith(b'\n'):
                    break
                self.offset = log.tell()
                if HEARTBEAT_LINE in line:
                    self.tick_lines += 1
                if HEARTBEAT_LINE in line or b'Done (' in line:
                    self.last_progress = now
                if b'Stopping server' in line or b'Saving worlds' in line:
                    self.last_progress = now
        if self.last_progress is not None and now - self.last_progress >= self.stall_seconds:
            return f'no server ticks for {self.stall_seconds}s (boot {self.boot}, {self.tick_lines} heartbeats)'
        return None

    def capture(self, directory, group, reason):
        last = self.out / 'last-actions.jsonl'
        timeline = self.out / 'timeline.jsonl'
        with timeline.open() if timeline.is_file() else open('/dev/null') as source:
            actions = deque(source, maxlen=36)
        last.write_text(''.join(actions))
        pid_file = directory / 'server.pid'
        if not pid_file.is_file():
            return
        pid = int(pid_file.read_text())
        try:
            if group != os.getpgid(pid):
                return
        except ProcessLookupError:
            return
        for n in (1, 2):
            with (self.out / f'threads-{n}.txt').open('w') as dump:
                print(f'{reason}; JVM {pid}; capture {n}; monotonic={time.monotonic():.3f}', file=dump, flush=True)
                try:
                    result = subprocess.run(['jcmd', str(pid), 'Thread.print', '-l'], stdout=dump,
                                            stderr=subprocess.STDOUT, timeout=3)
                    if result.returncode:
                        self._sigquit(pid, dump)
                except (OSError, subprocess.TimeoutExpired) as exc:
                    print(exc, file=dump)
                    self._sigquit(pid, dump)
            time.sleep(2 if n == 1 else 0.5)

    @staticmethod
    def _sigquit(pid, dump):
        try:
            os.kill(pid, signal.SIGQUIT)
            print('SIGQUIT dump requested in server log', file=dump)
        except ProcessLookupError:
            print('JVM already exited', file=dump)
