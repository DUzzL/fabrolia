"""A cancelled portal transfer must not persist an already-used portal on the source pearl."""

from pathlib import Path
import shutil

from cases.pearls import CLIENTS, PACK, prepare, read_snapshots, setup, stock
from wire import offline_id


def run(s):
    name, = s.names
    setup(s)
    # One early logout is the positive control: there must be an actual
    # serialized projectile in flight before the portal plane at z=24.
    # At z=22.25 the second movement crosses the entire portal. A cooldown-only
    # fix cannot rely on finding the block again on the next movement.
    attempts = ((180, 5.5),) + ((220, 21.5), (365, 21.5), (220, 22.25)) * s.rounds
    violations = []
    wrong_landings = []
    late_saves = 0
    past_plane = 0
    for i, (delay, start_z) in enumerate(attempts):
        x = 8192 + 4096 * i
        prepare(s, x, start_z)
        s.packet(name, 'quit_after_use', yaw=0.0, pitch=0.0 if i else -6.5, delay_ms=delay)
        s.disconnect()
        player_file, = Path('world').glob(f'**/{offline_id(name)}.dat')
        snapshots = [Path(f'logout-{i}.dat')]
        shutil.copyfile(player_file, snapshots[-1])
        visible = None
        if start_z == 22.25:
            # Save the restored projectile again before its first flight tick.
            s.cmd('tick freeze')
            try:
                tick = s.ticks()
                s.connect()
                visible = s.count('type=ender_pearl')
                s.disconnect()
                s.check(s.ticks() == tick, 'World advanced during the frozen reconnect')
                snapshots.append(Path(f'frozen-{i}.dat'))
                shutil.copyfile(player_file, snapshots[-1])
            finally:
                s.cmd('tick unfreeze')
        s.connect()
        s.observe(f'confirmed-throw-{i}', [s.score(name, 'throws'), stock(s, name)], [i+1, 1])
        row, *frozen = read_snapshots(s, snapshots)
        if frozen:
            s.check(frozen == [row], f'Frozen relog changed the saved projectile: {row} -> {frozen}')
            # The launch pad is force-loaded. A Nether exit may still be hidden.
            s.check(visible <= 1 and (row[0] != 'minecraft:overworld' or visible == 1),
                    f'Unexpected live pearl count on frozen login: {visible}, saved {row}')
            past_plane += int(row[0] == 'minecraft:overworld' and float(row[2]) > 25)
        s.wait_ticks(6)
        # Vanilla can finish the shot while the connection is closing. Only a
        # saved projectile owes a landing after login. Never infer a landing
        # from empty selectors: a transfer can be invisible in both levels.
        if row != ['none']:
            late_saves += int(i > 0)
            s.until(lambda: s.test(f'in minecraft:the_nether if entity @a[name={name},distance=0..]')
                    or s.test(f'in minecraft:overworld positioned {x+.5} 81 28 if entity @a[name={name},distance=..3]'),
                    f'No landing after reconnect on throw {i}', 20)
        s.until(lambda: s.count('type=ender_pearl') == 0, 'Previous throw did not resolve', 20)
        sample = (s.data(f'entity {name}', 'Dimension'), s.data(f'entity {name}', 'Pos'))
        s.note('pearl-checkpoint', delay_ms=delay, start_z=start_z, saved=row,
               frozen_relog=bool(frozen), visible_at_freeze=visible, sample_after_login=sample)
        if sample[0] != '"minecraft:the_nether"' and (row != ['none'] or not s.test(
                f'in minecraft:overworld positioned {x+.5} 80 {start_z} if entity @a[name={name},distance=..0.2]')):
            wrong_landings.append(i)
        if not i:
            s.observe('in-flight-control', row[0] == 'minecraft:overworld' and int(row[1]) == 0 and float(row[2]) < 24, True)
        # A late logout may have no pearl (already landed), or a pearl in the
        # Nether, or one that hasn't entered yet. This lit gate is the only
        # portal the fresh projectile could have used. The wall at z=28 is
        # behind it: loading a source with cooldown lets the shot bypass it.
        if row[0] == 'minecraft:overworld' and int(row[1]) > 0:
            violations.append({'attempt': i, 'portal_cooldown': int(row[1]), 'z': float(row[2])})
    s.check(late_saves > 0, 'No late logout captured a projectile')
    if s.profile == 'fabric':
        s.check(past_plane > 0, 'No frozen relog exercised an Overworld pearl past the portal plane')
    s.observe('source-pearl-with-uncommitted-cooldown', violations, [])
    s.observe('wrong-dimension-after-landing', wrong_landings, [])
