"""Catch early minecart ticks, shifted conditional piston commands and lost mounts.

A moving cart also picks up a pig that a real player rides, exercising the
mid-tick passenger handoff that crashed in d2aac48. Single-player vehicle
roots must restore the same UUID and seat after both clients disconnect.
"""

import json


CLIENTS = 2
FIXES = ("d2aac48",)

OBJ = "stability_riders"
CART = "type=minecraft:minecart,tag=stability_piston_cart"
BOAT = "type=minecraft:oak_boat,tag=stability_boat"
CLOCK = "7 80 20"
PHASES = ("retracted", "first_push", "second_push", "settled")
PISTONS = (("direct", 24, "slime_block"), ("routed", 32, "gold_block"))
SCALE = 1_000_000


def _seat(player, vehicle):
    return f"as {player} on vehicle if entity @s[{vehicle}]"


def _mount(s, player, vehicle):
    s.cmd(f"ride {player} mount @e[{vehicle},limit=1]")
    s.check(s.test(_seat(player, vehicle)), f"{player} did not mount {vehicle}")


def _chain(player):
    cart = f"@e[{CART},limit=1]"
    for i in range(len(PHASES)):
        at = f"execute if score #step {OBJ} matches {i + 1}"
        yield False, f"{at} store result score #time{i} {OBJ} run time query gametime"
        yield False, f"{at} store result score #x{i} {OBJ} run data get entity {cart} Pos[0] {SCALE}"
        if i < 2:
            yield False, f"{at} store result score #vx{i} {OBJ} run data get entity {cart} Motion[0] {SCALE}"
        yield False, f"{at} store success score #seat{i} {OBJ} {_seat(player, CART)}"
        for kind, z, payload in PISTONS:
            state = f"if block 32 80 {z} minecraft:piston[extended={'false' if i == 0 else 'true'}]"
            if i == 0:
                state += f" if block 33 80 {z} minecraft:{payload}"
            elif i < 3:
                state += f" if block 34 80 {z} minecraft:moving_piston"
            else:
                state += f" if block 33 80 {z} minecraft:piston_head[facing=east] if block 34 80 {z} minecraft:{payload}"
            yield False, f"{at} store success score #{kind}{i} {OBJ} {state}"

    yield False, f"execute if score #step {OBJ} matches 1"
    yield True, "setblock 31 80 24 minecraft:redstone_block"
    yield True, (f"execute positioned 31 80 32 store success score #routed {OBJ} "
                 "run setblock ~ ~ ~ minecraft:redstone_block")
    yield True, f"scoreboard players add #fired {OBJ} 1"
    yield False, f"execute if score #step {OBJ} matches 4 run setblock {CLOCK} minecraft:air"
    yield True, f"scoreboard players add #done {OBJ} 1"


def _piston_order(s, player):
    s.rule("command_block_output", "false")
    s.cmd(f"scoreboard objectives add {OBJ} dummy")
    for holder in ("#step", "#done", "#routed", "#fired"):
        s.cmd(f"scoreboard players set {holder} {OBJ} 0")
    for _, z, payload in PISTONS:
        s.cmd(f"setblock 32 80 {z} minecraft:piston[facing=east]")
        s.cmd(f"setblock 33 80 {z} minecraft:{payload}")
    for x, (conditional, command) in enumerate(_chain(player), 9):
        state = f"facing=east,conditional={str(conditional).lower()}"
        s.cmd(f"setblock {x} 80 20 minecraft:chain_command_block[{state}]"
              f"{{auto:1b,TrackOutput:0b,Command:{json.dumps(command)}}}")
    repeat = json.dumps(f"scoreboard players add #step {OBJ} 1")
    s.cmd(f"setblock 8 80 20 minecraft:repeating_command_block[facing=east]"
          f"{{auto:0b,TrackOutput:0b,Command:{repeat}}}")
    s.cmd('summon minecraft:minecart 34.75 80.25 24.5 {NoGravity:1b,Tags:["stability_piston_cart"]}')
    _mount(s, player, CART)

    s.cmd(f"setblock {CLOCK} minecraft:redstone_block")
    s.until(lambda: s.score("#done", OBJ) > 0, "four scheduled piston samples")
    ticks = [s.score(f"#time{i}", OBJ) for i in range(len(PHASES))]
    s.observe("piston-command-chain", {
        "ticks": [tick - ticks[0] for tick in ticks],
        "steps": s.score("#step", OBJ),
        "routed_success": s.score("#routed", OBJ),
        "conditional_successor": s.score("#fired", OBJ),
        "completions": s.score("#done", OBJ),
        "clock_off": s.test(f"if block {CLOCK} minecraft:air"),
    }, {
        "ticks": [0, 1, 2, 3], "steps": 4, "routed_success": 1,
        "conditional_successor": 1, "completions": 1, "clock_off": True,
    })
    s.observe("direct-and-routed-piston-phases", {
        kind: {phase: s.score(f"#{kind}{i}", OBJ) for i, phase in enumerate(PHASES)}
        for kind, _, _ in PISTONS
    }, {kind: dict.fromkeys(PHASES, 1) for kind, _, _ in PISTONS})
    s.observe("cart-seated-through-push", [s.score(f"#seat{i}", OBJ) for i in range(len(PHASES))], [1] * 4)

    # The first half-push stops the cart at the moving face plus its own
    # radius and the piston gap (34.5 + .49 + .01). At that sample the
    # slime impulse must still be intact: the cart ticks before the push.
    x = [(s.score(f"#x{i}", OBJ) + 500) // 1000 for i in range(len(PHASES))]
    vx = [s.score(f"#vx{i}", OBJ) for i in range(2)]
    s.check(x[:2] == [34750, 35000] and vx == [0, SCALE],
            f"cart did not take an unconsumed first half-push: x={x}, vx={vx}")
    # At the last sample the piston is settled and cannot push again.
    s.check(x[1] < x[2] < x[3], f"cart failed to advance after the push: x={x}")
    s.observe("piston-cart-motion", {"x_milliblocks": x, "vx_microblocks": vx})


def _pickup_player_tree(s, player):
    pig = "type=minecraft:pig,tag=stability_pickup_pig"
    cart = "type=minecraft:minecart,tag=stability_pickup_cart"
    nested = f"{_seat(player, pig)} on vehicle if entity @s[{cart}]"
    s.fill("minecraft:rail[shape=east_west]", 10, 79, 30, 21, 79, 30)
    for i in range(s.rounds):
        s.cmd('summon minecraft:pig 15.5 79 30.5 {NoAI:1b,NoGravity:1b,Tags:["stability_pickup_pig"]}')
        _mount(s, player, pig)
        # Pickup needs speed >= 0.1 and is tested AFTER motion using a box
        # inflated by 0.2. Move into that band without hitting the pig first:
        # a physical collision with the rider's vehicle stops a faster cart.
        s.cmd('summon minecraft:minecart 14.25 79.0625 30.5 '
              '{Motion:[0.16d,0.0d,0.0d],Tags:["stability_pickup_cart"]}')
        s.wait_ticks(3)
        s.note("pickup", pig=s.data(f"entity @e[{pig},limit=1]", "Pos"),
               cart=s.data(f"entity @e[{cart},limit=1]", "Pos"))
        s.observe(f"cart-pickup-of-player-tree-{i + 1}", s.test(nested), True)
        s.cmd(f"ride {player} dismount")
        if i + 1 < s.rounds:
            # Move the departing vehicle and its passenger off the track
            # before removal. A dying pig can still block the next cart.
            s.move(player, 12, z=28)
            s.cmd(f"tp @e[{cart}] 24.5 79 30.5")
            s.cmd(f"kill @e[{cart}]")
            s.cmd(f"kill @e[{pig}]")
            s.until(lambda: s.count(cart) == s.count(pig) == 0, "Previous mount still selectable")
            s.wait_ticks(1)


def _boat_and_rejoin(s, cart_rider, boat_rider):
    s.cmd('summon minecraft:oak_boat 12.5 79 28.5 {NoGravity:1b,Tags:["stability_boat"]}')
    _mount(s, boat_rider, BOAT)
    s.cmd(f"ride {boat_rider} dismount")
    s.observe("boat-dismount", {
        "seated": s.test(f"as {boat_rider} on vehicle if entity @s"),
        "boats": s.count(BOAT),
    }, {"seated": False, "boats": 1})
    _mount(s, boat_rider, BOAT)

    mounts = (("cart", cart_rider, CART), ("boat", boat_rider, BOAT))
    uuids = {}
    for kind, rider, vehicle in mounts:
        s.check(s.count(vehicle) == 1 and s.test(_seat(rider, vehicle)),
                f"expected {rider} on the only test {kind} before disconnecting")
        uuids[kind] = s.data(f"entity @e[{vehicle},limit=1]", "UUID")
    s.disconnect()
    s.connect()
    s.wait_ticks(1)
    for kind, rider, vehicle in mounts:
        exact = f"{vehicle},nbt={{UUID:{uuids[kind]}}}"
        s.observe(f"rejoined-{kind}-seat", {
            "copies": s.count(vehicle),
            "same_vehicle": s.test(_seat(rider, exact)),
        }, {"copies": 1, "same_vehicle": True})


def run(s):
    cart_rider, boat_rider = s.names
    s.force(7, 16, 48, 34)
    s.fill("minecraft:stone", 7, 78, 16, 48, 78, 34)
    s.move(cart_rider, 24)
    s.move(boat_rider, 12, z=28)
    _piston_order(s, cart_rider)
    _pickup_player_tree(s, boat_rider)
    _boat_and_rejoin(s, cart_rider, boat_rider)
