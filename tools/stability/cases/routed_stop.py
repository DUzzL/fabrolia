"""Exercise routed command blocks during live player ticks and shutdown.

b13b489: selector-free scoreboard objective changes raced A5 player stat awards
and could crash the server in Scoreboard.forAllObjectives. f068a2e: a routed
command block could drain its batch inline on a stopping worker and deadlock.
"""

import json

CLIENTS = 2
FIXES = ("b13b489", "f068a2e")

X, Y, Z = 65, -63, 24
ANCHORS = (X, 1089)
LEDGER = "routed_cycles"
PLAY_TIME = "minecraft.custom:minecraft.play_time"
PLAY_OBJECTIVES = tuple(f"routed_play{i}" for i in range(8))
CYCLES_PER_WINDOW = 32


def install_chain(s):
    # Count attempts at the head and successes only after every add and remove.
    # Sticky checks run in the chain so a later good cycle cannot hide a bad one.
    commands = [
        (False, f"scoreboard players add #started {LEDGER} 1"),
        (False, f"execute if score #finished {LEDGER} < #checkpoint {LEDGER} "
                f"run scoreboard players set #fault {LEDGER} 1"),
        (False, f"execute store result score #tick {LEDGER} run time query gametime"),
        (False, f"execute if score #tick {LEDGER} <= #last_tick {LEDGER} "
                f"run scoreboard players set #fault {LEDGER} 2"),
        (False, f"scoreboard players operation #last_tick {LEDGER} = #tick {LEDGER}"),
    ]
    temporary = ("routed_tmp0", "routed_tmp1", "routed_tmp2")
    commands.extend((i != 0, f"scoreboard objectives add {obj} {PLAY_TIME}")
                    for i, obj in enumerate(temporary))
    commands.extend((True, f"scoreboard objectives remove {obj}") for obj in reversed(temporary))
    commands.extend([
        (True, f"scoreboard players add #finished {LEDGER} 1"),
        (False, f"execute unless score #started {LEDGER} = #finished {LEDGER} "
                f"run scoreboard players set #fault {LEDGER} 3"),
    ])
    for i, (conditional, command) in enumerate(commands):
        kind = "repeating" if i == 0 else "chain"
        state = f"facing=east,conditional={str(conditional).lower()}"
        nbt = f"{{auto:{int(i != 0)}b,TrackOutput:0b,Command:{json.dumps(command)}}}"
        s.cmd(f"setblock {X + i} {Y} {Z} minecraft:{kind}_command_block[{state}]{nbt}")
    s.cmd(f"setblock {X - 1} {Y} {Z} minecraft:redstone_block")


def independent_clocks(s):
    clocks = s.clocks()
    if all(name in clocks for name in s.names) and len({clocks[name][0] for name in s.names}) == CLIENTS:
        return clocks
    return None


def live_window(s, phase):
    for name, x in zip(s.names, ANCHORS):
        s.check(s.test(f"positioned {x + 0.5} {Y} {Z + 0.5} "
                       f"if entity @a[name={name},distance=..0.75]"),
                f"{phase}: {name} is not at its saved island anchor")

    # The last permanent objective shows that the real players traverse the
    # same criteria list that the island command blocks mutate.
    play = PLAY_OBJECTIVES[-1]
    s.until(lambda: s.test(" ".join(f"if score {name} {play} matches 1.." for name in s.names)),
            f"{phase}: players have not received play_time awards")
    clocks = (s.until(lambda: independent_clocks(s), f"{phase}: missing independent player islands")
              if s.profile != "vanilla" else None)
    before_stats = {name: s.score(name, play) for name in s.names}
    minimum = s.score("#finished", LEDGER) + CYCLES_PER_WINDOW
    s.until(lambda: s.score("#finished", LEDGER) >= minimum, f"{phase}: chain did not reach {minimum} cycles")
    for name, before in before_stats.items():
        after = s.score(name, play)
        s.check(after > before, f"{phase}: {name} stopped earning play_time ({before} -> {after})")
    if clocks is not None:
        now = independent_clocks(s)
        s.check(now is not None and all(now[name][1] > clocks[name][1] for name in s.names),
                f"{phase}: both islands did not advance ({clocks} -> {now})")

    fault = s.score("#fault", LEDGER)
    s.check(fault == 0, f"{phase}: chain fault {fault} (1: lost checkpointed work, "
                        "2: repeated or reversed tick, 3: incomplete or duplicate chain)")
    return s.score("#finished", LEDGER)


def run(s):
    s.rule("command_block_output", "false")
    s.cmd(f"scoreboard objectives add {LEDGER} dummy")
    for obj in PLAY_OBJECTIVES:
        s.cmd(f"scoreboard objectives add {obj} {PLAY_TIME}")
    for holder in ("#started", "#finished", "#checkpoint", "#fault", "#tick", "#last_tick"):
        s.cmd(f"scoreboard players set {holder} {LEDGER} {int(holder in ('#tick', '#last_tick')) * -1}")
    # All blocks belong to just one island: command-block cells on the same
    # level can couple. The other island supplies independent stat awards.
    for name, x in zip(s.names, ANCHORS):
        s.force(x, Z, x, Z)
        s.move(name, x, z=Z, y=Y)
    install_chain(s)
    completed = live_window(s, "before stop")

    for index in range(1, s.rounds + 1):
        # A new immutable floor, not a pre-shutdown save. The chain checks it
        # before adding new completions, even before clients have rejoined.
        s.cmd(f"scoreboard players set #checkpoint {LEDGER} {completed}")
        s.restart(active=True)
        s.check(s.test(f"if block {X - 1} {Y} {Z} minecraft:redstone_block"),
                f"restart {index}: the repeating block's power was not saved")
        saved = s.score("#checkpoint", LEDGER)
        s.check(saved == completed, f"restart {index}: expected checkpoint {completed}, got {saved}")
        resumed = live_window(s, f"restart {index}")
        s.observe(f"routed_work_resumed_after_active_stop_{index}", resumed >= saved + CYCLES_PER_WINDOW, True)
        completed = resumed
