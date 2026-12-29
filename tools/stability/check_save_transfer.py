"""Run the save interleaving separately: unlike the vanilla comparisons it needs two test mixins."""

import argparse
from contextlib import chdir
import os
from pathlib import Path
import subprocess
from tempfile import TemporaryDirectory
from zipfile import ZipFile

from runtime import prepare
from server import Server, canonical, check

ROOT = Path(__file__).resolve().parent
CLIENTS = 1


def run(server):
    server.current = 'transfer'
    server.cmd('setblock 0 -61 0 stone')
    server.cmd('setblock 1 -60 0 chest')
    server.cmd('tp Wire001 0.5 -60 0.5')
    server.cmd('item replace entity Wire001 hotbar.0 with diamond')
    server.wait_ticks(20)
    for i, destination in enumerate(('chest', 'player'), 1):
        Path('transfer').touch()
        # A unit stopped by the save may need another Main tick before its player can run.
        server.until(lambda: server.log.read_text().count('DIAMOND saved') == i and
                     server.log.read_text().count('DIAMOND transfer') == i, 'save and transfer to ' + destination)
        server.observe(destination, 'DIAMOND transfer to ' + destination in server.log.read_text(), True)


if __name__ == '__main__':
    import sys
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--eula', type=Path, required=True)
    parser.add_argument('--jar', type=Path, required=True)
    parser.add_argument('--cache', type=Path, default=Path.home() / '.cache/fabrolia-stability/26.4')
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    lines = [s.strip() for s in args.eula.read_text().splitlines() if s.strip().startswith('eula=')]
    check(lines == ['eula=true'], 'Pass an accepted Minecraft EULA file')
    output = args.output.resolve()
    output.mkdir(parents=True)
    jar = args.jar.resolve()
    assets = prepare(args.cache, {'fabric'}, offline=True)
    cp = os.pathsep.join(map(str, assets['classpath']))
    with TemporaryDirectory() as work, chdir(work):
        subprocess.run(['javac', '-proc:none', '-cp', cp + os.pathsep + str(jar), '-d', 'classes',
                        ROOT / 'SaveTransfer.java', ROOT / 'TransferHooks.java'], check=True)
        with ZipFile('probe.jar', 'w') as probe:
            for path in Path('classes').rglob('*.class'):
                probe.write(path, path.relative_to('classes'))
            probe.writestr('fabric.mod.json', canonical(dict(schemaVersion=1, id='savecheck', version='1',
                                                             environment='server', mixins=['check.mixins.json'])))
            probe.writestr('check.mixins.json', canonical(dict(required=True, package='savecheck.mixin',
                compatibilityLevel='JAVA_25', server=['TransferHooks$Save', 'TransferHooks$Transfer'],
                injectors={'defaultRequire': 1})))
        settings = dict(profile='fabric', processors=4, cases=['transfer'], rounds=1, tick_rate=20,
                        mods=[*assets['fabric'], jar, 'probe.jar'],
                        launch=['-cp', cp, 'net.fabricmc.loader.impl.launch.knot.KnotServer'])
        case = sys.modules[__name__]
        Server(case, settings, output).run(case)
