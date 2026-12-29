"""Control a single disposable Java 26.4 world. No server-side test mod."""

from contextlib import ExitStack
from errno import EADDRINUSE
from itertools import chain
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import socket
import struct
import subprocess
import sys
import time
from zipfile import ZipFile

from wire import offline_id

HOST = '127.0.0.1'
FLAT = dict(biome='minecraft:plains', layers=[dict(block='minecraft:bedrock', height=1)],
            lakes=False, features=False, structure_overrides=[])
ISLAND = re.compile(r'#\d+\s+([^\[]+?)\s*\[([^\]]+)\]\s+minecraft:overworld\s+island#\d+/gen\d+[^#\n]*?\bL=(\d+)')
ERROR = re.compile(r'/(?:ERROR|FATAL)\]|Exception in (?:thread |server tick loop)|Encountered an unexpected exception|'
                   r'Mixin apply failed|No chunk holder after ticket|portal-pending source received non-resolver removal|'
                   r'A5 Main ingress entered two handler bodies concurrently|MAIN_SYNC entity changed level/runtime|'
                   r'ConcurrentModificationException|StackOverflowError|OutOfMemoryError|Failed to save (?:chunk|player|level)|'
                   r'Failed to load data ?packs|Failed to load function|Exception (?:saving|loading) chunk|'
                   r'CROSS-DOMAIN|A5 entity ordinal overlapped|Exception stopping the server|This crash report has been saved')
COMMAND_ERROR = re.compile(r'Unknown or incomplete command|Incorrect argument for command|<--\[HERE\]|'
                           r'unexpected error occurred trying to execute|An internal error occurred|Unknown function')


def check(ok, message):
    if not ok:
        raise AssertionError(message)


def canonical(value):
    return json.dumps(value, sort_keys=True, allow_nan=False, ensure_ascii=False)


class Rcon:
    def __init__(self, port, password, timeout=35):
        self.sock = socket.create_connection((HOST, port), timeout=timeout)
        self.reader = self.sock.makefile('rb')
        try:
            self.send(1, 3, password)
            check(self.receive()[:2] == (1, 2), 'RCON authentication failed')
        except BaseException:
            self.close()
            raise

    def close(self):
        self.reader.close()
        self.sock.close()

    def send(self, rid, kind, text):
        body = text.encode() + b'\0\0'
        check(len(body) + 12 <= 1460, 'RCON request too long: put commands in the scenario pack')
        self.sock.sendall(struct.pack('<iii', len(body) + 8, rid, kind) + body)

    def receive(self):
        header = self.reader.read(4)
        if len(header) != 4:
            raise EOFError('Lost RCON connection')
        size, = struct.unpack('<i', header)
        check(10 <= size <= 65536, f'Invalid RCON frame: {size}')
        body = self.reader.read(size)
        check(len(body) == size and body.endswith(b'\0\0'), 'Truncated RCON frame')
        return (*struct.unpack_from('<ii', body), body[8:-2])

    def command(self, text):
        # Request an end marker from the listener, not another game command. Wait for
        # the first reply before writing it: the server can coalesce adjacent writes.
        self.send(1, 2, text)
        rid, kind, chunk = self.receive()
        check((rid, kind) == (1, 0), f'Unexpected RCON reply to {text!r}')
        chunks = [chunk]
        self.send(2, 0, '')
        while True:
            rid, kind, chunk = self.receive()
            if (rid, kind) == (2, 0):
                return b''.join(chunks).decode().strip()
            check((rid, kind) == (1, 0), 'Invalid response continuation')
            chunks.append(chunk)


def finish(proc, timeout):
    try:
        return proc.wait(timeout)
    except subprocess.TimeoutExpired:
        if proc.args[0] == 'java':
            proc.send_signal(signal.SIGQUIT)  # JVM dumps stacks to console.log before termination
            try:
                proc.wait(2)
            except subprocess.TimeoutExpired:
                pass
        proc.kill()
        proc.wait()
        raise
    finally:
        proc.stdin.close()


class Server:
    check = staticmethod(check)

    def __init__(self, case, settings, output):
        self.profile = settings['profile']
        self.rounds = settings['rounds']
        self.settings = settings
        self.load = settings.get('seed') is not None
        self.output = output
        self.home = Path.cwd()
        self.names = [f'Wire{i+1:03d}' for i in range(getattr(case, 'CLIENTS', 0))]
        self.terrain = getattr(case, 'TERRAIN', 'flat')
        self.proc = self.wire = self.rcon = None
        self._port_leases = ExitStack()
        self.starts = self.sessions = self.sent = 0
        self.quitting = False
        self.current = None
        self.shared = len(settings['cases']) > 1
        self.observations = {name: {} for name in settings['cases']}
        self.frozen = False
        self.timeline = (output / 'timeline.jsonl').open('w', buffering=1)
        self.env = {k: v for k, v in os.environ.items() if k not in
                    ('CLASSPATH', 'JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'POSITION_REMINDER')}
        (self.home / 'tmp').mkdir()
        self.env.update(HOME=str(self.home), TMPDIR=str(self.home / 'tmp'))
        Path('eula.txt').write_text('eula=true\n')  # runner requires explicit acceptance before any JVM
        Path('whitelist.json').write_text(canonical([{'name': n, 'uuid': str(offline_id(n))} for n in self.names]))
        self.mods = {}
        if self.profile != 'vanilla':
            Path('mods').mkdir()
            for src in map(Path, settings['mods']):
                with ZipFile(src) as jar:
                    mod = json.loads(jar.read('fabric.mod.json'))
                check(mod['id'] not in self.mods, f'Duplicate mod {mod["id"]}')
                self.mods[mod['id']] = mod['version']
                shutil.copyfile(src, Path('mods') / (mod['id'] + '.jar'))
        if pack := getattr(case, 'PACK', None):
            root = Path('world/datapacks/stability')
            root.mkdir(parents=True)
            (root / 'pack.mcmeta').write_text(canonical({'pack': {'description': 'stability',
                                                              'min_format': 129, 'max_format': 129}}))
            for name, contents in pack.items():
                file = root / name
                check(file.resolve().is_relative_to(root.resolve()), name)
                file.parent.mkdir(exist_ok=True, parents=True)
                file.write_text(contents, encoding='utf-8')

    def note(self, event, **fields):
        print(canonical({'event': event, 'case': self.current, 'at': round(time.monotonic(), 4), **fields}), file=self.timeline)

    def observe(self, label, value, *expected):
        observations = self.observations[self.current]
        check(isinstance(label, str) and label and label not in observations, f'Bad/duplicate observation {label!r}')
        self.note('observation', label=label, value=value)
        encoded = canonical(value)
        if expected:
            check(len(expected) == 1 and encoded == canonical(expected[0]),
                  f'{label}: expected {expected[0]!r}, got {value!r}')
        observations[label] = json.loads(encoded)
        return value

    def _alive(self):
        for label, proc in [('server', self.proc), ('client', self.wire)]:
            if proc and proc.poll() is not None and not (proc is self.wire and self.quitting and proc.returncode == 0):
                raise RuntimeError(f'{label} exited unexpectedly ({proc.returncode})')

    def until(self, predicate, description, timeout=15):
        # Existing case budgets are in seconds at nominal 20 TPS. For live
        # mechanics count opportunities to tick, not time on the CI runner.
        if not self.frozen:
            return self.until_ticks(predicate, description, 20 * timeout)
        return self._until_io(predicate, description, timeout)

    def _until_io(self, predicate, description, timeout):
        deadline = time.monotonic() + timeout
        while True:
            self._alive()
            value = predicate()
            if value:
                return value
            if time.monotonic() >= deadline:
                raise TimeoutError(description)
            time.sleep(0.04)

    def cmd(self, text):
        self._alive()
        check(not text.startswith('/') and '\n' not in text, f'Not one server command: {text!r}')
        if self.load:
            self.note('rcon-request', command=text)
        try:
            reply = self.rcon.command(text)
        except (OSError, EOFError):
            self.note('no-reply', command=text)
            raise
        self.note('command', command=text, reply=reply)
        check(not COMMAND_ERROR.search(reply), f'{text}: {reply}')
        if text in ('tick freeze', 'tick unfreeze'):
            self.frozen = text == 'tick freeze'
        return reply

    def console(self, *commands):
        self._alive()
        for text in commands:
            check(not text.startswith('/') and '\n' not in text, f'Not one server command: {text!r}')
            self.note('console', command=text)
        self.proc.stdin.write(('\n'.join(commands) + '\n').encode())
        self.proc.stdin.flush()

    def rule(self, name, value):
        reply = self.cmd(f'gamerule minecraft:{name} {value}')
        check(reply.endswith(f'set to {value}'), reply)
        return reply

    def test(self, conditions):
        answer = self.cmd('execute ' + conditions)
        if answer == '' and (' if ' in conditions or ' unless ' in conditions):
            return False  # a failed intermediate condition has no terminal feedback
        check(re.fullmatch(r'Test (passed|failed)(?:\. Count: \d+)?', answer), f'{conditions}: {answer!r}')
        return answer.startswith('Test passed')

    def count(self, filters):
        reply = self.cmd(f'execute if entity @e[{filters}]')
        if reply == 'Test failed':
            return 0
        match = re.fullmatch(r'Test passed\. Count: (\d+)', reply)
        check(match, f'{filters}: {reply!r}')
        return int(match[1])

    def data(self, target, path):
        reply = self.cmd(f'data get {target} {path}')
        match = re.search(r'has the following (?:(?:block|entity) data|contents): (.+)', reply, re.S)
        check(match, f'{target} {path}: {reply!r}')
        return match[1]

    def score(self, holder, objective):
        reply = self.cmd(f'scoreboard players get {holder} {objective}')
        match = re.search(r' has (-?\d+) ', reply)
        check(match, f'{holder} {objective}: {reply!r}')
        return int(match[1])

    def ticks(self):
        reply = self.cmd('time query gametime')
        match = re.fullmatch(r'The game time is (\d+) tick\(s\)', reply)
        check(match, f'Bad game clock: {reply!r}')
        return int(match[1])

    def _wait_game(self, start, budget, predicate=None, description=None):
        target = start + budget
        previous = start
        progress = time.monotonic()
        while True:
            tick = self.ticks()
            check(tick >= previous, f'World clock rewound: {previous} -> {tick}')
            if tick > previous:
                previous, progress = tick, time.monotonic()
            if predicate is not None:
                if tick <= target and (value := predicate()):
                    return value
                if tick >= target:
                    raise AssertionError(f'{description}: no match after {tick - start} game ticks')
            elif tick >= target:
                return tick
            limit = self.settings['stall_seconds'] + 8 if self.load else 25
            if time.monotonic() - progress >= limit:
                raise TimeoutError(f'World clock stopped at {tick} for {limit}s; waiting for {description or target}')
            time.sleep(0.04)

    def until_ticks(self, predicate, description, max_ticks):
        return self._wait_game(self.ticks(), max_ticks, predicate, description)

    def wait_ticks(self, n):
        self._wait_game(self.ticks(), n)

    def step(self, n=1):
        start = self.ticks()
        reply = self.cmd(f'tick step {n}')
        check(reply.startswith('Stepping '), reply)
        tick = self._wait_game(start, n)
        check(tick == start + n, f'Expected tick {start + n}, got {tick}')

    def force(self, x1, z1, x2, z2):
        bounds = f'{x1} {z1} {x2} {z2}'
        reply = self.cmd('forceload add ' + bounds)
        check(reply.startswith(('Marked ', 'No chunks were marked')), reply)
        for z in range(z1 // 16, z2 // 16 + 1):
            row = ' '.join(f'if loaded {x*16} 70 {z*16}' for x in range(x1 // 16, x2 // 16 + 1))
            self._until_io(lambda: self.test(row), f'Not loaded: {row}', 40)
        return bounds

    def fill(self, block, x1, y1, z1, x2, y2, z2):
        reply = self.cmd(f'fill {x1} {y1} {z1} {x2} {y2} {z2} {block}')
        check(reply.startswith(('Successfully filled', 'No blocks were filled')), reply)

    def move(self, name, x, z=24, y=79):
        reply = self.cmd(f'tp {name} {x + .5} {y} {z + .5}')
        check(reply.startswith(f'Teleported {name} to'), reply)

    def clocks(self):
        reply = self.cmd('fabrolia regions top verbose 10')
        return {name.strip(): (handle, int(tick)) for names, handle, tick in ISLAND.findall(reply)
                for name in names.split('+')}

    def save(self):
        reply = self.cmd('save-all flush')
        check('Saved the game' in reply, reply)

    def _reserve_ports(self):
        first, last = map(int, Path('/proc/sys/net/ipv4/ip_local_port_range').read_text().split())
        floor = max(1, int(Path('/proc/sys/net/ipv4/ip_unprivileged_port_start').read_text()))
        candidates = chain(range(max(last + 1, floor), 65536), range(first - 1, floor - 1, -1))
        ports = []
        # Avoid ephemeral TCP clients, and keep other workers off these numbers
        # with UDP leases that survive the handoff from the TCP probes to Java.
        for port in candidates:
            lease = socket.socket(type=socket.SOCK_DGRAM)
            try:
                lease.bind((HOST, port))
                with socket.socket() as probe:
                    probe.bind((HOST, port))
            except OSError as exc:
                lease.close()
                if exc.errno != EADDRINUSE:
                    raise
                continue
            self._port_leases.enter_context(lease)
            ports.append(port)
            if len(ports) == 2:
                return ports
        raise RuntimeError('No two free loopback ports outside the Linux ephemeral range')

    def _launch(self):
        self.frozen = False
        self.starts += 1
        log = self.output / f'server-{self.starts}.log'
        password = secrets.token_hex(24)
        self.port, rcon_port = self._reserve_ports()
        props = {'server-ip': HOST, 'server-port': self.port, 'enable-rcon': 'true', 'rcon.port': rcon_port,
                 'rcon.password': password, 'broadcast-rcon-to-ops': 'false', 'enable-status': 'false',
                 'online-mode': 'false', 'white-list': 'true', 'enforce-secure-profile': 'false', 'network-compression-threshold': -1,
                 'pause-when-empty-seconds': -1, 'level-seed': 20261212, 'spawn-protection': 0, 'allow-flight': 'true',
                 'difficulty': 'normal', 'view-distance': 6, 'simulation-distance': 6, 'max-players': max(len(self.names), 20)}
        if self.terrain == 'flat':
            props.update({'level-type': 'minecraft:flat', 'generator-settings': json.dumps(FLAT), 'generate-structures': 'false'})
        if self.load:
            # These disposable worlds test orderly saves, not loss of power. Flush on save,
            # not on every sector of thousands of newly generated chunks.
            props['sync-chunk-writes'] = 'false'
        Path('server.properties').write_text(''.join(f'{k}={v}\n' for k, v in props.items()))
        java = ['java', '-Xms256M', '-Xmx2G', f'-XX:ActiveProcessorCount={self.settings["processors"]}', f'-Duser.home={self.home}',
                f'-Djava.io.tmpdir={self.home / "tmp"}', '-Duser.language=en', '-Duser.country=US']
        if self.load:
            # On SIGTERM Log4j's hook can close the console before Minecraft's hook logs the save.
            java.append('-Dlog4j.shutdownHookEnabled=false')
        self.note('boot', profile=self.profile, mods=self.mods, terrain=self.terrain, start=self.starts)
        with log.open('wb') as out:
            self.proc = subprocess.Popen([*java, *self.settings['launch'], '--nogui'], stdin=subprocess.PIPE,
                                         stdout=out, stderr=subprocess.STDOUT, env=self.env)
        self.log = log
        Path('server.pid').write_text(str(self.proc.pid))
        receipts = (f'Starting Minecraft server on {HOST}:{self.port}', f'RCON running on {HOST}:{rcon_port}', 'Done (')
        rcon_failure = f'Unable to initialise RCON on {HOST}:{rcon_port}'
        with log.open(errors='replace') as reader:
            missing = set(receipts)
            def ready():
                for line in reader:
                    if rcon_failure in line or 'FAILED TO BIND TO PORT!' in line:
                        raise RuntimeError(f'{log.name}: {line.strip()}')
                    missing.difference_update([part for part in missing if part in line])
                return not missing
            self._until_io(ready, 'Server did not finish boot or bind both loopback listeners', 120)
        text = log.read_text(errors='replace')
        check('Starting minecraft server version 26.4' in text, 'Not a 26.4 server')
        if self.profile == 'vanilla':
            check('Fabric Loader' not in text, 'Vanilla must start without Fabric')
        else:
            for mod, version in self.mods.items():
                check(re.search(rf'(?m)^\s*- {re.escape(mod)} {re.escape(version)}\s*$', text), f'Did not load {mod} {version}')
        rcon_timeout = max(35, self.settings['stall_seconds'] + 8) if self.load else 35
        self.rcon = Rcon(rcon_port, password, rcon_timeout)
        if self.settings['tick_rate'] != 20:
            self.cmd(f'tick rate {self.settings["tick_rate"]}')
        self.wait_ticks(2)
        if self.profile != 'vanilla':
            status = self.cmd('fabrolia regions')
            check(re.search(r'Async islands\s*:?\s*on\b', status, re.I), f'Islands inactive: {status}')
        if self.starts == 1:
            if self.load:
                self.cmd('scoreboard objectives add load_heartbeat dummy')
            for key, value in [('spawn_mobs','false'), ('advance_time','false'), ('mob_drops','false'),
                               ('random_tick_speed','0'), ('command_blocks_work','true'), ('command_block_output','false')]:
                self.rule(key, value)
            self.cmd('time set 6000')
            self.cmd('weather clear 100000')
            if self.terrain == 'flat':
                self.cmd('setworldspawn 8 -63 24')
        if self.names:
            self.connect()

    def connect(self):
        check(self.names and self.wire is None, 'Unexpected connect')
        self.sessions += 1
        self.wire_log = self.output / f'clients-{self.sessions}.log'
        with self.wire_log.open('wb') as stream:
            self.wire = subprocess.Popen([sys.executable, '-B', str(Path(__file__).with_name('wire.py')),
                                          str(self.port), str(len(self.names))], stdin=subprocess.PIPE,
                                         stdout=stream, stderr=subprocess.STDOUT, env=self.env)
        self._until_io(lambda: f'READY {len(self.names)}\n' in self.wire_log.read_text(errors='replace'), 'Login not acknowledged', 75)
        self.until(lambda: set(re.findall(r'\bWire\d{3}\b', self.cmd('list'))) == set(self.names), 'Missing players')
        self.cmd('effect give @a minecraft:resistance infinite 4 true')

    def packet(self, name, action, **fields):
        self.packets([{'name': name, 'action': action, **fields}])

    def packets(self, requests):
        self._alive()
        waiting = set()
        lines = []
        for msg in requests:
            self.sent += 1
            waiting.add(self.sent)
            msg = dict(msg, id=self.sent)
            self.note('packet', **msg)
            self.quitting |= msg['action'] == 'quit_after_use'
            lines.append(canonical(msg))
        with self.wire_log.open('rb') as receipts:
            receipts.seek(0, 2)
            self.wire.stdin.write(('\n'.join(lines) + '\n').encode())
            self.wire.stdin.flush()

            def sent():
                while waiting:
                    offset = receipts.tell()
                    line = receipts.readline()
                    if not line.endswith(b'\n'):
                        receipts.seek(offset)
                        return False
                    if line.startswith(b'SENT '):
                        waiting.discard(int(line[5:]))
                return True

            self._until_io(sent, f'Clients did not send all {len(lines)} actions', 15)

    def _finish_clients(self, stopping=False):
        wire, self.wire = self.wire, None
        if wire:
            if not self.quitting and wire.poll() is None:
                wire.stdin.write(b'quit\n')
                wire.stdin.flush()
            rc = finish(wire, 10)
            self.quitting = False
            if rc:
                last = self.wire_log.read_text(errors='replace').splitlines()[-1:]
                # Vanilla may close the socket before the final disconnect
                # message is flushed. Only accept EOF if the server confirms
                # closing this exact connection during the requested stop.
                reason = last[0] if last else ''
                eof = re.fullmatch(r'wire: (Wire\d+) \[play\]: server closed the connection', reason)
                shutdown = self.log.read_text(errors='replace').partition('Stopping server')[2] if stopping else ''
                clean_close = eof and f'{eof[1]} lost connection: Server closed' in shutdown
                check(stopping and rc == 1 and (clean_close or 'multiplayer.disconnect.server_shutdown' in reason),
                      f'Client exited {rc}: {self.wire_log.name}: {last}')

    def disconnect(self):
        self._finish_clients()
        self.until(lambda: self.cmd('list').startswith('There are 0 of a max of ') and self.count('type=player') == 0,
                   'Roster did not empty after logout', 35)

    def _stop(self, active=False, terminate=False):
        errors = []
        def attempt(fn):
            try:
                fn()
            except Exception as exc:
                errors.append(exc)
        attempt(self._alive)
        if not active:
            attempt(self._finish_clients)
        if self.rcon:
            attempt(self.rcon.close)
            self.rcon = None
        proc = self.proc
        if proc:
            def stop_server():
                if proc.poll() is None:
                    self.note('shutdown', method='SIGTERM' if terminate else 'stop', active=active)
                    if terminate:
                        proc.terminate()
                    else:
                        proc.stdin.write(b'stop\n')
                        proc.stdin.flush()
                rc = finish(proc, 45)
                check(rc == (128 + signal.SIGTERM if terminate else 0), f'JVM exited {rc}')
            attempt(stop_server)
            self.proc = None
        self._port_leases.close()
        if proc:
            if active:
                attempt(lambda: self._finish_clients(stopping=True))
            text = self.log.read_text(errors='replace')
            lines = text.splitlines()
            for i, line in enumerate(lines):
                if ERROR.search(line):
                    details = [line]
                    if i + 1 < len(lines) and not lines[i+1].startswith('['):
                        details.append(lines[i+1])
                    errors.insert(0, RuntimeError(f'{self.log.name}: {" ".join(details)[:600]}'))
                    break
            if 'Stopping server' not in text or 'Saving worlds' not in text:
                errors.append(RuntimeError('Missing orderly stop/save'))
            for report in [*Path('crash-reports').glob('*.txt'), *Path('.').glob('hs_err_pid*.log')]:
                shutil.copyfile(report, self.output / report.name)
                errors.append(RuntimeError(f'Crash report written: {report.name}'))
        if errors:
            raise ExceptionGroup('Server shutdown failed', errors)

    def restart(self, active=False, *, terminate=False):
        self._stop(active, terminate)
        self._launch()

    def run(self, case):
        try:
            self._launch()
            case.run(self)
            for name, values in self.observations.items():
                check(values, f'{name} returned without observations')
            self._alive()
        finally:
            try:
                self._stop()
            finally:
                self.timeline.close()
