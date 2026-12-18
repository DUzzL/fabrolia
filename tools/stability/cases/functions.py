"""Exercise stale function membership and wrong-chunk reads after player transfers,
non-local enchantment tick callbacks, nested returns, timer queue edits and reload.

A re-arming function reads the block at each player's actual feet and records an
arrival only at that player's intended destination. It stays active across reload.
"""

import json

CLIENTS = 2
FIXES = ("64c3540", "3a245dc", "f0a0efe")

_X = (-1016, 1032)
_Y = -63
_Z = 24
_EVENTS = "sfn_events"


def _pair_move(west_role_site, east_role_site):
    # Arm both requests before either move, in one command execution.
    return (
        f"scoreboard players set @a[tag=sfn_west] sfn_target {west_role_site + 1}\n"
        f"scoreboard players set @a[tag=sfn_east] sfn_target {east_role_site + 1}\n"
        f"tp @a[tag=sfn_west] {_X[west_role_site] + 0.5} {_Y} {_Z + 0.5}\n"
        f"tp @a[tag=sfn_east] {_X[east_role_site] + 0.5} {_Y} {_Z + 0.5}\n"
    )


PACK = {
    "data/minecraft/tags/function/load.json": '{"values":["stability_fn:load"]}\n',
    "data/stability_fn/function/load.mcfunction": (
        "execute if data storage stability_fn:state reload_armed "
        "run scoreboard players add #loads sfn_events 1\n"
    ),
    "data/stability_fn/predicate/west.json": (
        '{"type":"minecraft:location_check","predicate":{"block":{"blocks":"minecraft:torch"}}}\n'
    ),
    "data/stability_fn/predicate/east.json": (
        '{"type":"minecraft:location_check","predicate":{"block":{"blocks":"minecraft:soul_torch"}}}\n'
    ),
    "data/stability_fn/function/cross.mcfunction": _pair_move(1, 0),
    "data/stability_fn/function/home.mcfunction": _pair_move(0, 1),
    "data/stability_fn/function/transfers.mcfunction": (
        "execute as @a[scores={sfn_target=1}] at @s positioned ~ ~ ~ "
        "if predicate stability_fn:west run function stability_fn:arrived\n"
        "execute as @a[scores={sfn_target=2}] at @s positioned ~ ~ ~ "
        "if predicate stability_fn:east run function stability_fn:arrived\n"
        "schedule function stability_fn:transfers 1t replace\n"
    ),
    "data/stability_fn/function/arrived.mcfunction": (
        "scoreboard players set @s sfn_target 0\n"
        "scoreboard players add @s sfn_arrivals 1\n"
    ),
    "data/stability_fn/function/invoke.mcfunction": (
        "execute as @a at @s run function stability_fn:player\n"
    ),
    "data/stability_fn/function/player.mcfunction": (
        "execute store result score @s sfn_value store success score @s sfn_success "
        "run function stability_fn:outer\n"
        "scoreboard players add @s sfn_resumed 1\n"
    ),
    "data/stability_fn/function/outer.mcfunction": (
        "return run function stability_fn:inner\n"
        "scoreboard players add #unreachable sfn_events 1\n"
    ),
    "data/stability_fn/function/inner.mcfunction": (
        "scoreboard players add @s sfn_entered 1\n"
        f"execute if block ~ ~ ~ minecraft:torch run setblock ~2 {_Y} ~ minecraft:emerald_block\n"
        f"execute if block ~ ~ ~ minecraft:soul_torch run setblock ~2 {_Y} ~ minecraft:lapis_block\n"
        "execute if block ~ ~ ~ minecraft:torch run return 37\n"
        "return fail\n"
        "scoreboard players add #unreachable sfn_events 1\n"
    ),
    "data/stability_fn/enchantment/receipt.json": json.dumps({
        "description": "Stability receipt",
        "supported_items": "minecraft:wooden_sword",
        "weight": 1,
        "max_level": 1,
        "min_cost": {"base": 1, "per_level_above_first": 0},
        "max_cost": {"base": 1, "per_level_above_first": 0},
        "anvil_cost": 1,
        "slots": ["mainhand"],
        "effects": {
            "minecraft:tick": [{
                "effect": {"type": "minecraft:run_function", "function": "stability_fn:enchanted"},
            }],
        },
    }) + "\n",
    "data/stability_fn/function/enchanted.mcfunction": (
        "item replace entity @s weapon.mainhand with minecraft:air\n"
        f"setblock ~4 {_Y} ~ minecraft:amethyst_block\n"
        "scoreboard players add #enchanted sfn_events 1\n"
        "scoreboard players add @s sfn_enchanted 1\n"
    ),
    # One tick of submission: duplicate (id, due tick) appends coalesce.
    # The late append and replacement are due together; neither reads the other.
    "data/stability_fn/function/arm_timers.mcfunction": (
        "schedule function stability_fn:appended 3t append\n"
        "schedule function stability_fn:appended 3t append\n"
        "schedule function stability_fn:appended 9t append\n"
        "schedule function stability_fn:replaced 4t append\n"
        "schedule function stability_fn:replaced 6t append\n"
        "schedule function stability_fn:replaced 9t replace\n"
        "schedule function stability_fn:cancelled 5t append\n"
        "schedule function stability_fn:cancelled 10t append\n"
        "execute store result score #removed sfn_events run schedule clear stability_fn:cancelled\n"
        "schedule function stability_fn:checkpoint 8t replace\n"
        "schedule function stability_fn:done 13t replace\n"
    ),
    "data/stability_fn/function/appended.mcfunction": (
        "scoreboard players add #appended sfn_events 1\n"
        "execute if entity @s run scoreboard players add #leaked_executor sfn_events 1\n"
        "scoreboard players add @a sfn_events 1\n"
    ),
    "data/stability_fn/function/replaced.mcfunction": (
        "scoreboard players add #replaced sfn_events 1\n"
        f"execute as @a at @s run setblock ~3 {_Y} ~ minecraft:diamond_block\n"
    ),
    "data/stability_fn/function/cancelled.mcfunction": "scoreboard players add #cancelled sfn_events 1\n",
    "data/stability_fn/function/checkpoint.mcfunction": (
        "scoreboard players operation #early_appends sfn_events = #appended sfn_events\n"
        "scoreboard players operation #early_replaces sfn_events = #replaced sfn_events\n"
    ),
    "data/stability_fn/function/done.mcfunction": "scoreboard players add #done sfn_events 1\n",
    "data/stability_fn/function/stop_loop.mcfunction": (
        "execute store result score #loop_removed sfn_events run schedule clear stability_fn:transfers\n"
        "scoreboard players set @a[tag=sfn_west] sfn_target 2\n"
        "scoreboard players set @a[tag=sfn_east] sfn_target 1\n"
        "schedule function stability_fn:recover 6t replace\n"
    ),
    "data/stability_fn/function/recover.mcfunction": (
        "function stability_fn:invoke\n"
        "scoreboard players add #recovered sfn_events 1\n"
    ),
}


def _scores(s, objective):
    return [s.score(player, objective) for player in s.names]


def _await_player_scores(s, objective, minimum, description):
    conditions = " ".join(f"if score {p} {objective} matches {minimum}.." for p in s.names)
    s.until(lambda: s.test(conditions), description)


def _await_event(s, holder, description):
    s.until(lambda: s.test(f"if score {holder} {_EVENTS} matches 1.."), description)


def _site_blocks(s, offset, west, east):
    return [
        s.test(f"if block {x + offset} {_Y} {_Z} minecraft:{block}")
        for x, block in zip(_X, (west, east), strict=True)
    ]


def _move_and_arrive(s, direction, count):
    s.cmd(f"function stability_fn:{direction}")
    _await_player_scores(s, "sfn_arrivals", count, f"both players received arrival {count}: {direction}")
    scores = _scores(s, "sfn_arrivals")
    s.check(scores == [count, count], f"arrival {count} ({direction}) executed unexpected counts: {scores}")


def _observe_returns(s, phase, calls, values, success):
    s.observe(f"{phase}-nested-return", {
        "entered": _scores(s, "sfn_entered"),
        "resumed": _scores(s, "sfn_resumed"),
        "value": _scores(s, "sfn_value"),
        "success": _scores(s, "sfn_success"),
        "unreachable": s.score("#unreachable", _EVENTS),
    }, {
        "entered": [calls, calls],
        "resumed": [calls, calls],
        "value": values,
        "success": success,
        "unreachable": 0,
    })
    s.observe(f"{phase}-return-blocks", _site_blocks(s, 2, "emerald_block", "lapis_block"), [True, True])


def run(s):
    for role, player, x in zip(("west", "east"), s.names, _X, strict=True):
        s.move(player, x, z=_Z, y=_Y)
        s.cmd(f"tag {player} add sfn_{role}")
    chunks = " ".join(f"if loaded {x} {_Y} {_Z}" for x in _X)
    s.until(lambda: s.test(chunks), "both distant player chunks loaded")
    for x, block in zip(_X, ("torch", "soul_torch"), strict=True):
        s.cmd(f"setblock {x} {_Y} {_Z} minecraft:{block}")

    for objective in (_EVENTS, "sfn_target", "sfn_arrivals", "sfn_enchanted",
                      "sfn_entered", "sfn_resumed", "sfn_value", "sfn_success"):
        s.cmd(f"scoreboard objectives add {objective} dummy")
        s.cmd(f"scoreboard players set @a {objective} 0")
    for objective in ("sfn_value", "sfn_success"):
        s.cmd(f"scoreboard players set @a {objective} -1")
    for holder in ("#loads", "#unreachable", "#appended", "#replaced",
                   "#cancelled", "#leaked_executor", "#enchanted"):
        s.cmd(f"scoreboard players set {holder} {_EVENTS} 0")

    s.cmd("function stability_fn:invoke")
    _observe_returns(s, "initial", 1, [37, 0], [1, 0])

    s.cmd("schedule function stability_fn:transfers 1t replace")
    arrivals = 0
    for _ in range(2 * s.rounds):
        for direction in ("cross", "home"):
            arrivals += 1
            _move_and_arrive(s, direction, arrivals)
    s.observe("transfer-arrivals", _scores(s, "sfn_arrivals"), [arrivals, arrivals])

    s.cmd("item replace entity @a weapon.mainhand with minecraft:wooden_sword")
    s.cmd("enchant @a stability_fn:receipt 1")
    _await_player_scores(s, "sfn_enchanted", 1, "both enchantment tick callbacks")
    s.observe("enchantment-callbacks", {
        "shared": s.score("#enchanted", _EVENTS),
        "players": _scores(s, "sfn_enchanted"),
        "sites": _site_blocks(s, 4, "amethyst_block", "amethyst_block"),
    }, {"shared": 2, "players": [1, 1], "sites": [True, True]})

    s.cmd(f"execute as {s.names[0]} at @s run function stability_fn:arm_timers")
    _await_event(s, "#done", "timer queue passed every originally scheduled due tick")
    s.observe("timer-queue-edits", {
        holder: s.score(f"#{holder}", _EVENTS)
        for holder in ("early_appends", "early_replaces", "appended", "replaced",
                       "removed", "cancelled", "leaked_executor")
    }, {
        "early_appends": 1, "early_replaces": 0, "appended": 2, "replaced": 1,
        "removed": 2, "cancelled": 0, "leaked_executor": 0,
    })
    s.observe("timer-player-fanout", _scores(s, _EVENTS), [2, 2])
    s.observe("timer-player-blocks", _site_blocks(s, 3, "diamond_block", "diamond_block"), [True, True])

    s.cmd("data modify storage stability_fn:state reload_armed set value 1b")
    before_load = s.score("#loads", _EVENTS)
    s.cmd("reload")
    s.until(lambda: s.score("#loads", _EVENTS) > before_load, "new datapack load-tag receipt")
    arrivals += 1
    _move_and_arrive(s, "cross", arrivals)

    for x in _X:
        s.cmd(f"setblock {x + 2} {_Y} {_Z} minecraft:air")
    # Leave new arrival requests at the now-correct sites. They must stay
    # unconsumed after clearing the loop, while a fresh timer runs normally.
    s.cmd("function stability_fn:stop_loop")
    _await_event(s, "#recovered", "post-reload scheduled function ran after clearing the loop")
    s.observe("reload-load-tag", s.score("#loads", _EVENTS) - before_load, 1)
    s.observe("cleared-active-loop", {
        "removed": s.score("#loop_removed", _EVENTS),
        "arrivals": _scores(s, "sfn_arrivals"),
        "pending": _scores(s, "sfn_target"),
    }, {"removed": 1, "arrivals": [arrivals, arrivals], "pending": [2, 1]})
    _observe_returns(s, "reloaded", 2, [0, 37], [0, 1])
