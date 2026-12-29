#!/usr/bin/env python3
"""Independent crash reproductions and differential Java 26.4 checks (Linux, Python 3.11+, JDK 25)."""

import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
import hashlib
import importlib
import json
import math
import os
from pathlib import Path
import secrets
import signal
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET
from zipfile import ZipFile

from load import TickWatch
from oracle import Oracle
from server import Server, canonical, check
from worlds import World, group_cases, world_name

ROOT = Path(__file__).resolve().parent
PROFILES = ('vanilla', 'fabric', 'c2me', 'lithium', 'ppps', 'stack')
# Known open reproductions are run explicitly, never turned into passing assertions.
CANARIES = {'pearl_save', 'self_warp', 'tnt_admission', 'portal_ow'}
PARITY = {'entities', 'redstone', 'transfers', 'riders', 'portal_hol', 'portal_hol_far', 'portal_hol_player',
          'portal_hol_skip', 'portal_burst'}
# Seeded workloads under load; they take --seed and --minutes and run apart from the fixed cases.
LOAD = {'player_portals', 'player_teleports', 'island_churn', 'command_mix', 'restart_busy'}
# A focused selection, not a partition: the new regressions also run in stability.
MACHINES = {
    'redstone', 'redstone_inputs', 'piston_edges', 'sticky_blocks', 'torch_burnout', 'bulbs',
    'vibrations', 'rail_signal', 'crafter', 'circuit_restart', 'island_factories', 'boss_duel',
    'tnt_chain', 'tnt_dispenser', 'tnt_reload', 'tnt_flight', 'piston_restart',
}


def scenarios(suite):
    names = {p.stem for p in (ROOT / 'cases').glob('*.py') if not p.name.startswith('_')}
    groups = {'stability': names - CANARIES - PARITY - LOAD, 'parity': PARITY,
              'machines': MACHINES, 'canary': CANARIES, 'all': names - LOAD, 'load': LOAD}
    return sorted(names & groups[suite])


def worker():
    cfg = json.loads(Path('job.json').read_text())
    world = World(cfg['cases'], load=cfg['seed'] is not None)
    report = Path(cfg['output'])
    server = Server(world, cfg, report)
    try:
        server.run(world)
    finally:
        if server.current is not None:
            (report / 'interrupted-site').write_text(server.current)
    # Never publish a partially completed world, even if some sites finished.
    (report / 'world.json').write_text(canonical(server.observations) + '\n')


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def launch_plan(args):
    from runtime import prepare
    if set(args.profiles) != {'vanilla'}:
        check(args.jar is not None, 'Pass --jar for a Fabric run, or --profiles vanilla')
        with ZipFile(args.jar) as jar:
            mod = json.loads(jar.read('fabric.mod.json'))
            check(mod.get('id') == 'fabrolia', 'Expected a Fabric Fabrolia release JAR')
    assets = prepare(args.cache.resolve(), set(args.profiles), args.offline)
    plans = {}
    for profile in args.profiles:
        if profile == 'vanilla':
            plans[profile] = dict(launch=['-jar', str(assets['vanilla'][0])], mods=[])
        else:
            mods = [*assets[profile], args.jar.resolve()]
            ids = set()
            for path in mods:
                with ZipFile(path) as jar:
                    ids.add(json.loads(jar.read('fabric.mod.json'))['id'])
            expected = {'fabric-api', 'fabrolia'}
            if profile in ('c2me', 'lithium', 'stack'):
                expected.add('c2me')
            if profile in ('lithium', 'stack'):
                expected.add('lithium')
            if profile in ('ppps', 'stack'):
                expected.add('perplayerspawns')
            check(ids == expected, f'{profile}: required {expected}, got {ids}')
            cp = os.pathsep.join(map(str, assets['classpath']))
            plans[profile] = dict(launch=['-cp', cp, 'net.fabricmc.loader.impl.launch.knot.KnotServer'], mods=list(map(str, mods)))
    return plans


def stop_group(group, sig):
    try:
        os.killpg(group, sig)
    except ProcessLookupError:
        pass


def run_one(args, names, profile, plan, cancel):
    world = world_name(names)
    out = args.output / world / profile
    out.mkdir(parents=True)
    start = time.monotonic()
    failure = None
    watch = TickWatch(out, args.stall_seconds) if args.seed is not None else None
    with tempfile.TemporaryDirectory(prefix='fab-stability-') as work, (out / 'driver.log').open('wb') as log:
        directory = Path(work)
        (directory / 'job.json').write_text(canonical(dict(
            cases=names, profile=profile, output=str(out), rounds=args.rounds,
            tick_rate=args.tick_rate, processors=args.processors, seed=args.seed, minutes=args.minutes,
            stall_seconds=args.stall_seconds, **plan)))
        job = subprocess.Popen([sys.executable, '-B', str(Path(__file__).resolve()), '--execute'], cwd=work,
                               stdout=log, stderr=subprocess.STDOUT, start_new_session=True)
        timeline = out / 'timeline.jsonl'
        last_io, stamp = start, None
        try:
            while True:
                try:
                    status = job.wait(timeout=0.5)
                except subprocess.TimeoutExpired:
                    now = time.monotonic()
                    if timeline.exists() and (updated := timeline.stat().st_mtime_ns) != stamp:
                        last_io, stamp = now, updated
                    if cancel.is_set():
                        failure = 'cancelled'
                    elif now - start >= args.timeout:
                        failure = f'external deadline {args.timeout}s exceeded'
                    elif now - last_io >= 150:
                        failure = 'unresponsive worker: no timeline events for 150s'
                    elif watch:
                        failure = watch.stalled(now)
                    if not failure:
                        continue
                    pid_file = directory / 'server.pid'
                    if watch and not cancel.is_set():
                        watch.capture(directory, job.pid, failure)
                    elif pid_file.is_file():
                        pid = int(pid_file.read_text())
                        try:
                            if os.getpgid(pid) == job.pid:
                                os.kill(pid, signal.SIGQUIT)
                                try:
                                    job.wait(2)
                                except subprocess.TimeoutExpired:
                                    pass
                        except ProcessLookupError:
                            pass
                    stop_group(job.pid, signal.SIGTERM)
                    try:
                        job.wait(3)
                    except subprocess.TimeoutExpired:
                        pass
                    break
                if status:
                    lines = (out / 'driver.log').read_text(errors='replace').splitlines()
                    errors = [line.strip(' |') for line in lines if 'Error:' in line and
                              not line.lstrip(' |').startswith(('raise ', 'except '))]
                    failure = next((e for e in errors if e.startswith('RuntimeError: server-')), None)
                    if not failure:
                        failure = errors[0] if errors else (lines[-1] if lines else f'worker exit {status}')
                break
        finally:
            stop_group(job.pid, signal.SIGKILL)  # descendants, including a deadlocked JVM
            job.wait()
    observations = out / 'world.json'
    result = json.loads(observations.read_text()) if not failure and observations.is_file() else {}
    if not failure and (set(result) != set(names) or not all(result.values())):
        failure = 'Missing or empty world results'
    elapsed = time.monotonic() - start
    print(f'{world}/{profile}: {failure or "completed"} ({elapsed:.1f}s)', flush=True)
    return names, profile, result, failure, round(elapsed, 3)


def record(args, results, names, profile, values, failure=None, seconds=0, *, cached=False):
    # Preserve per-case reports, but charge the shared JVM's duration only once.
    world = world_name(names)
    site = args.output / world / profile / 'interrupted-site'
    failed_at = site.read_text() if failure and site.is_file() else None
    for index, name in enumerate(names):
        observed = values[name] if not failure else {}
        if observed:
            out = args.output / name / profile
            out.mkdir(parents=True, exist_ok=True)
            (out / 'observations.json').write_text(canonical(observed) + '\n')
        blocked = failure and failed_at and name != failed_at
        results[name, profile] = dict(values=observed, failure=failure, cached=cached,
                                      blocked_by=failed_at if blocked else None,
                                      seconds=seconds if index == 0 else 0, world=world)


def mismatch(reference, actual):
    differences = []
    for k in sorted(set(reference) | set(actual)):
        if k not in reference or k not in actual or canonical(reference[k]) != canonical(actual[k]):
            differences.append(f"{k}: vanilla={reference.get(k, '<absent>')!r}, actual={actual.get(k, '<absent>')!r}")
    return '\n'.join(differences)


def summarize(args, rows):
    """The table of a load run for the job summary of GitHub Actions."""
    if not (path := os.environ.get('GITHUB_STEP_SUMMARY')):
        return
    lines = [f'### Load run: seed {args.seed}, {args.minutes:g} min per scenario', '',
             f'Repeat one with `tools/stability/run.py --jar <jar> --profiles <profile> --case <scenario> '
             f'--seed {args.seed} --minutes {args.minutes:g}`.', '',
             '| scenario | profile | result | seconds | what the run did |', '|---|---|---|---|---|']
    for row in rows:
        activity = args.output / row['world'] / row['profile'] / f'activity-{row["scenario"]}.json'
        did = activity.read_text().strip() if activity.is_file() else ''
        error = row['error'] and ' '.join(row['error'].split())[:300].replace('|', '\\|')
        result = f'**failed**: {error}' if error else 'passed'
        lines.append(f'| {row["scenario"]} | {row["profile"]} | {result} | {row["seconds"]:.0f} | {did} |')
    with open(path, 'a', encoding='utf-8') as summary:
        summary.write('\n'.join(lines) + '\n')


def report(args, results):
    suite = ET.Element('testsuite', name='Fabrolia stability', tests=str(len(results)))
    failures = skipped = warnings = 0
    rows = []
    for name in args.cases:
        base = results[name, 'vanilla']
        for profile in args.profiles:
            row = results[name, profile]
            error, blocked = row['failure'], row['blocked_by']
            warning = None
            if not error and profile != 'vanilla':
                if base['failure']:
                    blocked = 'vanilla reference'
                else:
                    error = mismatch(base['values'], row['values'])
                    if error and name == 'tnt_admission':
                        from cases.tnt_admission import admission_warning
                        warning = admission_warning(profile, base['values'], row['values'])
            count = len(row['values'])
            test = ET.SubElement(suite, 'testcase', classname=profile, name=name, time=str(row['seconds']))
            if blocked:
                skipped += 1
                error = f'Blocked by {blocked} in {row["world"]}'
                ET.SubElement(test, 'skipped', message=error)
            elif warning:
                warnings += 1
                notice = f'WARNING {name}/{profile}: {warning}'
                prefix = '::warning::' if os.environ.get('GITHUB_ACTIONS') == 'true' else ''
                print(prefix + notice, flush=True)
                ET.SubElement(test, 'system-out').text = notice + '\n' + error
                error = None
            elif error:
                failures += 1
                print(f'FAIL {name}/{profile}: {error[:600]}', flush=True)
                ET.SubElement(test, 'failure', message=error[:350]).text = error
            result = dict(scenario=name, profile=profile, observations=count, world=row['world'],
                          seconds=row['seconds'], cached=row['cached'], blocked_by=blocked,
                          error=error or None, warning=warning)
            if args.seed is not None:
                result.update(seed=args.seed, minutes=args.minutes)
            rows.append(result)
    suite.set('failures', str(failures))
    suite.set('skipped', str(skipped))
    ET.ElementTree(suite).write(args.output / 'junit.xml', encoding='utf-8', xml_declaration=True)
    (args.output / 'results.json').write_text(json.dumps(rows, indent=2) + '\n')
    if args.seed is not None:
        summarize(args, rows)
    hits = sum(row['cached'] for row in rows)
    print(f'{len(rows) - failures - skipped - warnings}/{len(rows)} checks passed; {warnings} warnings; {skipped} blocked; '
          f'{hits} cached vanilla; {args.output}', flush=True)
    return int(failures + skipped != 0)


def positive(value):
    if int(value) < 1:
        raise argparse.ArgumentTypeError('must be positive')
    return int(value)


def positive_minutes(value):
    minutes = float(value)
    if not math.isfinite(minutes) or not 0 < minutes <= 15:
        raise argparse.ArgumentTypeError('must be positive and at most 15')
    return minutes


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--profiles', nargs='+', choices=PROFILES, default=['vanilla'],
                        help='Compare to vanilla (reuse verified results unless running vanilla alone). '
                             'fabric=Fabrolia+API; c2me=fabric+C2ME; lithium=c2me+Lithium; '
                             'ppps=fabric+Per Player Spawns; stack=lithium+Per Player Spawns')
    parser.add_argument('--jar', type=Path, help='built Fabric Fabrolia JAR (not needed for vanilla)')
    parser.add_argument('--suite', choices=('stability', 'machines', 'parity', 'canary', 'load', 'all'), default='stability')
    parser.add_argument('--case', dest='cases', nargs='+', choices=scenarios('all') + scenarios('load'),
                        help='explicit cases instead of the suite')
    parser.add_argument('--rounds', type=positive, default=1, help='increase repetitions inside collision-sensitive scenarios')
    parser.add_argument('--seed', type=int, help='replay a load workload (default: print a randomly generated seed)')
    parser.add_argument('--minutes', type=positive_minutes, help='nominal minutes of complete load cycles per scenario (default: 1)')
    parser.add_argument('--stall-seconds', type=positive, default=25, help='fail a load case after this long with no tick receipt')
    parser.add_argument('--shard', help='one-based shard, e.g. 2/3')
    parser.add_argument('--jobs', type=positive, help='concurrent worlds (default: one per four CPUs, up to two)')
    parser.add_argument('--timeout', type=positive, help='hard wall deadline per world including boot and shutdown, in seconds')
    parser.add_argument('--tick-rate', type=positive, default=20, help='game ticks per second for slow-clock verification')
    parser.add_argument('--isolated', action='store_true', help='give each site its own JVM for diagnosis')
    parser.add_argument('--fresh-vanilla', action='store_true', help='ignore cached references and regenerate on success')
    parser.add_argument('--oracle-dir', type=Path, help='vanilla observations, separate from the runtime JARs')
    parser.add_argument('--cache', type=Path, default=Path.home() / '.cache/fabrolia-stability/26.4')
    parser.add_argument('--offline', action='store_true', help='use only pinned assets already in cache')
    parser.add_argument('--eula', type=Path, help='existing accepted eula.txt; alternatively set MC_EULA=true after acceptance')
    parser.add_argument('--output', type=Path, help='new, empty evidence directory (defaults to a fresh directory)')
    parser.add_argument('--list', action='store_true', help='list selected cases without downloading or launching anything')
    parser.add_argument('--list-worlds', action='store_true', help='show which sites share a server on each profile')
    args = parser.parse_args()
    if args.tick_rate > 20:
        parser.error('--tick-rate must be between 1 and 20')
    args.cases = list(dict.fromkeys(args.cases or scenarios(args.suite)))
    load = bool(LOAD.intersection(args.cases))
    if load:
        if not LOAD.issuperset(args.cases):
            parser.error('select load cases separately from the fixed stability cases')
        args.seed = secrets.randbits(63) if args.seed is None else args.seed
        args.minutes = 1.0 if args.minutes is None else args.minutes
    elif args.seed is not None or args.minutes is not None:
        parser.error('--seed and --minutes require load cases')
    worlds = group_cases(args.cases, args.isolated)
    if args.shard:
        try:
            i, n = map(int, args.shard.split('/'))
            if not 1 <= i <= n:
                raise ValueError
        except ValueError:
            parser.error('invalid --shard; expected 1 <= index <= count')
        worlds = worlds[i-1::n]
    if not worlds:
        parser.error('empty shard')
    args.cases = [name for names in worlds for name in names]
    if args.list_worlds:
        for names in worlds:
            print(f'{world_name(names)}: {", ".join(names)}')
        return 0
    if args.list:
        for name in args.cases:
            module = importlib.import_module('cases.' + name)
            print(f"{name}: {(module.__doc__ or '').splitlines()[0]}")
        return 0
    if args.eula:
        lines = [line.strip() for line in args.eula.read_text().splitlines() if line.strip().startswith('eula=')]
        accepted = lines == ['eula=true']
    else:
        accepted = os.environ.get('MC_EULA') == 'true'
    if not accepted:
        parser.error('Minecraft EULA required: https://aka.ms/MinecraftEULA (see --eula)')
    args.profiles = list(dict.fromkeys(['vanilla', *args.profiles]))
    cpus = len(os.sched_getaffinity(0))
    args.jobs = args.jobs or min(2, max(1, cpus // 4))
    args.processors = min(4, max(1, cpus // args.jobs))
    # Last-resort wall cap, not a TPS assertion. Allow even one game tick/sec
    # through the longest flight; stalled clocks and silent workers fail earlier.
    args.timeout = args.timeout or (360 + math.ceil(180 * args.minutes) if load else 150 + 660 * args.rounds)
    args.output = args.output.resolve() if args.output else Path(tempfile.mkdtemp(prefix='fab-results-'))
    args.output.mkdir(exist_ok=True, parents=True)
    check(not any(args.output.iterdir()), 'Refusing to overwrite results')
    print(f'Results: {args.output}', flush=True)
    if load:
        print(f'Load seed: {args.seed}; nominal minutes per scenario: {args.minutes:g}', flush=True)
    plans = launch_plan(args)
    artifacts = {Path(path) for plan in plans.values() for path in plan['mods']}
    artifacts.add(Path(plans['vanilla']['launch'][1]))
    for plan in plans.values():
        if plan['launch'][0] == '-cp':
            artifacts.update(map(Path, plan['launch'][1].split(os.pathsep)))
            break
    java = subprocess.check_output(['java', '-version'], stderr=subprocess.STDOUT, text=True).strip()
    hashes = {f.name: digest(f) for f in sorted(artifacts)}
    oracle = Oracle(args.oracle_dir or args.cache / 'vanilla-observations', ROOT,
                    hashes[Path(plans['vanilla']['launch'][1]).name], java, args.rounds, args.tick_rate,
                    args.processors, workload=(args.seed, args.minutes) if load else None)
    keys = {names: oracle.key(names) for names in worlds}
    manifest = dict(game='26.4', cases=args.cases, profiles=args.profiles, rounds=args.rounds, jobs=args.jobs,
                    processors=args.processors, tick_rate=args.tick_rate, java=java, sha256=hashes,
                    worlds={world_name(names): dict(cases=names, reference=keys[names]) for names in worlds})
    if load:
        manifest.update(seed=args.seed, minutes=args.minutes, stall_seconds=args.stall_seconds)
    (args.output / 'manifest.json').write_text(json.dumps(manifest, indent=2) + '\n')
    cancel = threading.Event()
    results = {}
    def stop(signum, frame):
        raise KeyboardInterrupt
    signal.signal(signal.SIGTERM, stop)
    signal.signal(signal.SIGHUP, stop)
    with ThreadPoolExecutor(max_workers=args.jobs) as executor:
        jobs = []
        try:
            for names in worlds:
                profiles = args.profiles
                if len(profiles) > 1 and not args.fresh_vanilla:
                    cached = oracle.load(keys[names], names)
                    if cached is not None:
                        record(args, results, names, 'vanilla', cached, cached=True)
                        print(f'{world_name(names)}/vanilla: cached {keys[names][:12]}', flush=True)
                        profiles = profiles[1:]
                for profile in profiles:
                    jobs.append(executor.submit(run_one, args, names, profile, plans[profile], cancel))
            for job in as_completed(jobs):
                names, profile, values, failure, seconds = job.result()
                record(args, results, names, profile, values, failure, seconds)
                if profile == 'vanilla' and not failure:
                    oracle.save(keys[names], values)
        finally:
            cancel.set()
            for job in jobs:
                job.cancel()
    return report(args, results)


if __name__ == '__main__':
    if sys.argv[1:] == ['--execute']:
        worker()
    else:
        sys.exit(main())
