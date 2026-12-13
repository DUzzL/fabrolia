"""Copper transport across a grid edge with a live rider and a remote observer.

646ea82 avoids a ridden-tree lend deadlocking with a copper container window;
5cdcd97 lets player-order waits find the parked owner behind such a window.
This overlaps the relevant gameplay, not a guarantee of a private reservation.
"""

import json

CLIENTS = 2
FIXES = ("646ea82", "5cdcd97")

EDGE, Y, Z = 128, -63, 24
SOURCE = f"{EDGE - 2} {Y} {Z}"
DEST = f"{EDGE + 4} {Y} {Z}"
CART_X, CART_Z, REMOTE_X = EDGE - 5, Z + 5, 1089
CART_FILTER = "type=minecraft:minecart,tag=fab_copper_cart"
CART = f"@e[{CART_FILTER},limit=1]"
GOLEM_FILTER = "type=minecraft:copper_golem,tag=fab_copper_sorter"
GOLEM = f"@e[{GOLEM_FILTER},limit=1]"
EAST_GOLEM = f"@e[{GOLEM_FILTER},x={EDGE + 1},y={Y},z={Z - 3},dx=7,dy=2,dz=6,limit=1]"
LEDGER, PLAY = "copper_work", "copper_play"
COUNT = 13  # The golem can move this entire stack in one trip.
ITEM = "minecraft:amethyst_shard"
MARK = 'minecraft:custom_data={fab_stability:"copper"}'
DEPOSIT = f"{ITEM}[{MARK},count~{COUNT}]"


def _chest(pos, full):
    if full:
        return f"if items block {pos} container.0 {DEPOSIT} unless data block {pos} Items[1]"
    return f"unless data block {pos} Items[0]"


def _phase(s, phase, cargo, counters):
    state = (f"if block {SOURCE} minecraft:copper_chest if block {DEST} minecraft:chest "
             f"if entity {GOLEM} unless entity @e[type=minecraft:item] {cargo}")
    s.until(lambda: s.test(state), f"copper {phase}: expected intact deposit at this stage")

    # Sample *inside* each cargo stage: an advance observed only on entering
    # and leaving the carrying interval could come from outside that interval.
    advanced = " ".join(f"if score {holder} {obj} matches {s.score(holder, obj) + 1}.."
                        for holder, obj in counters)
    progressed = s.until(lambda: s.test(f"{advanced} {state}"),
                         f"copper {phase}: command and both play-time scores did not advance with intact cargo")
    s.observe(f"copper-{phase}-conserved-with-progress", progressed, True)


def run(s):
    rider, remote = s.names
    s.rule("command_block_output", "false")
    s.cmd(f"scoreboard objectives add {LEDGER} dummy")
    s.cmd(f"scoreboard objectives add {PLAY} minecraft.custom:minecraft.play_time")
    s.cmd(f"scoreboard players set #cycles {LEDGER} 0")

    s.force(CART_X, Z, EDGE + 4, CART_Z)
    s.force(REMOTE_X, Z, REMOTE_X, Z)
    s.move(rider, CART_X - 2, z=CART_Z, y=Y)
    s.move(remote, REMOTE_X, z=Z, y=Y)
    s.cmd(f'summon minecraft:minecart {CART_X + .5} {Y + .25} {CART_Z + .5} '
          '{NoGravity:1b,Tags:["fab_copper_cart"]}')
    s.cmd(f"ride {rider} mount {CART}")
    mounted = f"as {rider} on vehicle if entity @s[{CART_FILTER}]"
    remote_here = f"if entity @a[name={remote},x={REMOTE_X + .5},y={Y},z={Z + .5},distance=..2]"
    s.check(s.test(f"{remote_here} {mounted}"), "players were not at the mount and remote anchor")

    # Only the distant anchor has a command block. The clock has to observe
    # both real clients (including the vehicle relation) for a cycle to count.
    command = f"execute {remote_here} {mounted} run scoreboard players add #cycles {LEDGER} 1"
    s.cmd(f"setblock {REMOTE_X} {Y} {Z - 2} minecraft:repeating_command_block"
          f"{{auto:0b,TrackOutput:0b,Command:{json.dumps(command)}}}")
    s.cmd(f"setblock {REMOTE_X - 1} {Y} {Z - 2} minecraft:redstone_block")
    counters = (("#cycles", LEDGER), (rider, PLAY), (remote, PLAY))
    live_scores = " ".join(f"if score {holder} {obj} matches 1.." for holder, obj in counters)
    s.until(lambda: s.test(live_scores), "the repeating observer and both play-time scores did not start")

    s.cmd(f"setblock {SOURCE} minecraft:copper_chest")
    s.cmd(f"setblock {DEST} minecraft:chest")
    s.cmd(f"item replace block {SOURCE} container.0 with {ITEM}[{MARK}] {COUNT}")
    s.cmd(f'summon minecraft:copper_golem {EDGE - .5} {Y} {Z + .5} '
          '{Tags:["fab_copper_sorter"]}')
    empty_hand = f"unless items entity {GOLEM} weapon.mainhand *"
    _phase(s, "pickup", f"{_chest(SOURCE, True)} {_chest(DEST, False)} {empty_hand}", counters)
    _phase(s, "carrying-east", f"{_chest(SOURCE, False)} {_chest(DEST, False)} "
           f"if items entity {EAST_GOLEM} weapon.mainhand {DEPOSIT}", counters)
    _phase(s, "delivered", f"{_chest(SOURCE, False)} {_chest(DEST, True)} {empty_hand}", counters)
    s.observe("copper-golem-count", s.count("type=minecraft:copper_golem"), 1)
    no_player_cargo = " ".join(f"unless items entity @a {slots} {ITEM}[{MARK}]"
                              for slots in ("hotbar.*", "inventory.*", "weapon.offhand"))
    s.observe("copper-players-still-anchored-without-cargo",
              s.test(f"{remote_here} {mounted} {no_player_cargo}"), True)
    s.cmd(f"setblock {REMOTE_X - 1} {Y} {Z - 2} minecraft:air")
