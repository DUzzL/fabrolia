# TickStasis water timing

A working teleport can still leave a broken receiver. Check the arrival, all four
tripwire rows and the return of both stations to idle independently.

## Repeat the water check

Run from the repository root on Linux with Python 3.11+, JDK 25, a built Fabric
jar and an existing accepted test EULA. Leave the optional water flag off.

```sh
python3 -B tools/stability/run.py --case piston_water --profiles vanilla fabric \
  --fresh-vanilla --jobs 1 --jar "$FABROLIA_JAR" --eula "$EULA_FILE"
```

[FurryMileon's case](https://github.com/FurryMileon/fabrolia/commit/7e83cbd4fe73053e46889732ba48258085c5d17d)
isolates the deadline on Java 26.4. Two short pulses restore a waterlogged
trapdoor at +4. Water due at +5 reaches the string before the horizontal
piston's block event that tick. Water due at +6 finds the piston already moving
and the string survives. The sustained push restores a dry trapdoor. All three
outcomes are required for vanilla parity.

`-Dfabrolia.deferPistonTrapdoorFluid=true` is a public, default-off workaround.
For the matching layout it reschedules an earlier water tick to one normal water
delay after restoration if the block state still matches. It changes vanilla
behaviour and can hide a legitimate washout. It cannot prevent a piston from
breaking string directly.

## Reproduce the stock receiver failure

Use a fresh disposable world for each trial. This test destroys string.

1. Install the [TickStasis 2.8.3 fixture](https://github.com/DUzzL/fabrolia/pull/10#issuecomment-7766530283).
   The original schematic is by `Avallon__`. Run the setup commands. Keep the
   sky clear and use one player at each station, 1,024 blocks apart.
   Cycle the upper and lower lecterns back to zero-based pages 1/0 west and
   0/1 east. Cycle both levers once and let the machine settle.
2. At 20 TPS verify both levers are off. Let X be 68 west or 1092 east.
   Check that all eight dust positions at (X..X+7,134,12) are at zero.
   Both rows at (X-1..X+8,130,10) and (X-1..X+8,134,11) must have
   attached, unpowered hooks and string. Check that the rear dust at (X-3,139,11)
   and comparator at (X-3,138,10) are off too. Reject a dirty start.
3. With no pearl loaded and no note input, use the east lever (1089,130,11).
   Count the actual on transition as +0 at game time modulo 20 equal to 18.
   Switch it off at +27. Verify the actual block transitions since packet timing
   can shift the input. Watch the west station for at least 240 game ticks.

Two instrumented trials per build, with the guard off, gave the following offsets
from lever-on. Each triple shows the second wet restoration at (68,134,10),
flow into the upper string at (68,134,11), then extension at (77,134,10).

| Server | First trial | Repeat | Upper row lost |
| --- | --- | --- | --- |
| Vanilla 26.4 | 214 / 215 / 216 | 215 / 216 / 217 | 2/2 |
| [PR #10](https://github.com/Zimso/fabrolia/commit/cb23c3e0d0bfd5a130051f95fa7348a92b52fa5f) | 214 / 215 / 216 | 215 / 216 / 217 | 2/2 |
| [Review build](https://github.com/FurryMileon/fabrolia/commit/7e83cbd4fe73053e46889732ba48258085c5d17d) | 214 / 215 / 216 | 214 / 215 / 216 | 2/2 |

In the first vanilla trace, the update at +210 scheduled water for +215.
The downward piston began moving at +212. Restoring the wet trapdoor at +214
left the earlier deadline in place. The same ordering on vanilla establishes
a machine failure path even without a pearl. Other send failures need their
own traces.

In one separate PR #10 run with the workaround enabled, the log recorded eight
four-tick deferrals. Water due at +215 was rescheduled to +219 and all four
rows stayed intact. This single control only checks protection for this input.

## Receiver experiments

In an earlier reset design, 54 of 106 arrivals missed the original lower hook.
The West3 prototype used observers to watch a line of loose string one block
above and one block south of the lower line for descending pearls.
Across one clean send per phase, direction and build, 108/120 arrived.
The destination reset on 108/108 arrivals, including 50 without lower-hook
contact. Both ends reset on 104/108. All four rows survived those 120 windows.
A separate reload collision broke string mechanically on all three builds.
Most runs were accelerated. The selected trials cannot establish a reliability rate.

West5 isolated the new dust from the lever with a repeater. All ten sends at
phases 14 and 16 arrived and reset (6 vanilla, 2 PR, 2 review). In a separate
challenge, releasing the lever at phase 5 after a 100-tick hold with a loaded
pearl and no note produced simultaneous drops at +121 after release and
activated both receivers on all three builds. Vanilla and PR #10 teleported
without a request. The review build left both stations unready. The stock
vanilla control also teleported without a note.

This prototype is unsafe for unattended use. A replacement still needs to reject
that activation and survive reloads while accepting late contacts.
