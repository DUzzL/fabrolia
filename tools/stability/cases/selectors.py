"""Entity selectors by tag, scores and type tag stay exact as tags, scores and entities change.

Function selectors are parsed once and re-run across every change, so anything they remember about
an empty tag or objective must be re-proved. Command blocks drive comparators and wires, and a
command-block farm harvests the nearest projectile, so wrong selections are visible in the world.
The type-tag checks run below and above 1024 loaded entities.
"""

import re

CLIENTS = 0

_Y = 80
_PROBES = "storage stability_sel:probe"
# Command block z per redstone sensor, in the order of the observed levels.
_SENSORS = {2: "@e[tag=sel_unique]", 4: "@e[scores={sel_a=1..,sel_b=0}]",
            6: "@e[type=#minecraft:impact_projectiles]"}
_HARVEST_Z = 8

_TAG_PROBES = {
    "unique": "@e[tag=sel_unique]",
    "not_unique": "@e[tag=sel_t,tag=!sel_unique]",
    "nbt": "@e[tag=sel_nbt]",
    "merged": "@e[tag=sel_merged]",
    "ghost": "@e[tag=sel_ghost]",
    "not_ghost": "@e[tag=!sel_ghost,tag=sel_t]",
    "untagged": "@e[type=minecraft:marker,tag=]",
    "tagged": "@e[type=minecraft:marker,tag=!]",
}
_SCORE_PROBES = {
    "missing": "@e[scores={sel_missing=0..}]",
    "a": "@e[scores={sel_a=1..}]",
    "zero": "@e[scores={sel_a=0}]",
    "ab": "@e[scores={sel_a=1..,sel_b=0}]",
    "a_missing": "@e[scores={sel_a=..9,sel_missing=..9}]",
    "tagged": "@e[type=minecraft:marker,tag=sel_t,scores={sel_a=0..}]",
}
_TYPE_PROBES = {
    "all": "@e[type=#minecraft:impact_projectiles]",
    "by_tag": "@e[tag=sel_proj,type=#minecraft:impact_projectiles]",
    "not_type": "@e[tag=sel_proj,type=!#minecraft:impact_projectiles]",
    "arrows": "@e[type=#minecraft:arrows]",
    "scored": "@e[scores={sel_id=1..3},type=#minecraft:impact_projectiles]",
    "ghost": "@e[type=#minecraft:impact_projectiles,tag=sel_ghost]",
    "filler": "@e[type=minecraft:marker,tag=sel_filler]",
    "snowball": "@e[type=minecraft:snowball]",
}
# Each has a distinct distance from the origin, so sorted order and limits are exact.
_ORDERS = {
    "first": "@e[type=#minecraft:impact_projectiles,limit=4]",
    "nearest": "@e[type=#minecraft:impact_projectiles,sort=nearest,limit=4]",
    "furthest": "@e[type=#minecraft:impact_projectiles,sort=furthest,limit=3]",
    "filtered": "@e[type=#minecraft:impact_projectiles,tag=sel_proj,scores={sel_id=4..9},sort=nearest,limit=3]",
    "negated": "@e[scores={sel_id=..6},tag=!sel_p6,type=#minecraft:impact_projectiles,sort=furthest,limit=2]",
}
# Every summonable member that holds still (a firework rocket does not); index + 1 is its sel_id.
_PROJECTILES = ("arrow", "snowball", "egg", "trident", "small_fireball", "spectral_arrow", "fireball",
                "wind_charge", "ice_ball", "dragon_fireball", "wither_skull", "breeze_wind_charge")
_SLOTS = (7, 2, 11, 4, 9, 1, 12, 5, 3, 10, 6, 8)
# Nearer to the origin than any projectile: nearest+limit must filter before it limits.
_BYSTANDERS = ((0, 0.25, "splash_potion"), (0, 1.0, "marker"), (0, 1.75, "armor_stand"))
_ORIGIN = "0.5 84 20.5"


def _lines(*lines):
    return "".join(line + "\n" for line in lines)


def _count_function(selectors):
    lines = [f"data modify {_PROBES} v set value {{}}"]
    for name, selector in selectors.items():
        lines += [
            "scoreboard players set #c sel_out 0",
            f"execute as {selector} run scoreboard players add #c sel_out 1",
            f"execute store result {_PROBES} v.{name} int 1 run scoreboard players get #c sel_out",
        ]
    return _lines(*lines)


def _order_function(selector):
    return _lines(
        f"data modify {_PROBES} order set value []",
        f"execute positioned {_ORIGIN} as {selector} run function stability_sel:record",
    )


def _summon(kind, x, extra_tags):
    tags = ",".join(f'"{tag}"' for tag in ("sel_t", "sel_proj", *extra_tags))
    return f"summon minecraft:{kind} {x} 84 20.5 {{NoGravity:1b,Tags:[{tags}]}}"


def _arm_function():
    lines = []
    for index, (kind, slot) in enumerate(zip(_PROJECTILES, _SLOTS, strict=True), 1):
        lines += [_summon(kind, 3 * slot + 0.5, (f"sel_p{index}",)),
                  f"scoreboard players set @e[tag=sel_p{index}] sel_id {index}"]
    lines += [_summon(kind, base + offset, ()) for base, offset, kind in _BYSTANDERS]
    return _lines(*lines)


_FUNCTIONS = {
    "probe_tags": _count_function(_TAG_PROBES),
    "probe_scores": _count_function(_SCORE_PROBES),
    "probe_types": _count_function(_TYPE_PROBES),
    **{f"order_{name}": _order_function(selector) for name, selector in _ORDERS.items()},
    "record": _lines(
        f"data modify {_PROBES} order append value 0",
        f"execute store result {_PROBES} order[-1] int 1 run scoreboard players get @s sel_id",
    ),
    "arm": _arm_function(),
    "fill": _lines('summon minecraft:marker 8.5 90 40.5 {Tags:["sel_filler"]}') * 1100,
    "harvest": _lines("setblock ~ 79 ~ minecraft:gold_block", "kill @s"),
    "pulse": _lines(*(f"setblock -1 {_Y} {z} minecraft:redstone_block" for z in _SENSORS)),
    "release": _lines(*(f"setblock -1 {_Y} {z} minecraft:air" for z in _SENSORS)),
}
PACK = {f"data/stability_sel/function/{name}.mcfunction": body for name, body in _FUNCTIONS.items()}


def _rig(s, z, command):
    s.cmd(f'setblock 0 {_Y} {z} minecraft:command_block[facing=east]{{Command:"{command}",TrackOutput:0b}}')
    s.cmd(f"setblock 1 {_Y} {z} minecraft:comparator[facing=west]")
    s.cmd(f"setblock 2 {_Y} {z} minecraft:redstone_wire")


def _levels(s):
    """Run every sensor once and return the comparator strengths: the selected counts."""
    s.cmd("function stability_sel:pulse")
    s.step(4)
    levels = [int(s.data(f"block 1 {_Y} {z}", "OutputSignal")) for z in _SENSORS]
    s.cmd("function stability_sel:release")
    return levels


def _counts(s, probe):
    s.cmd(f"function stability_sel:probe_{probe}")
    return {name: int(value) for name, value in re.findall(r"(\w+): (-?\d+)", s.data(_PROBES, "v"))}


def _check(s, label, probe, expected, levels):
    s.observe(label, {"selected": _counts(s, probe), "redstone": _levels(s)},
              {"selected": expected, "redstone": levels})


def _summon_subject(s, *tags):
    nbt = "{Tags:[" + ",".join(f'"{tag}"' for tag in tags) + "]}" if tags else ""
    s.cmd(f"summon minecraft:marker 8.5 82 8.5 {nbt}".rstrip())


def _tag_values(unique, not_unique, nbt=0, merged=0, not_ghost=3, tagged=3):
    return {"unique": unique, "not_unique": not_unique, "nbt": nbt, "merged": merged, "ghost": 0,
            "not_ghost": not_ghost, "untagged": 1, "tagged": tagged}


def _score_values(a=0, zero=0, ab=0, tagged=0):
    return {"missing": 0, "a": a, "zero": zero, "ab": ab, "a_missing": 0, "tagged": tagged}


def _tags(s):
    for index in (1, 2, 3):
        _summon_subject(s, "sel_t", f"sel_m{index}")
    _summon_subject(s)

    def check(label, *values, **more):
        expected = _tag_values(*values, **more)
        _check(s, label, "tags", expected, [expected["unique"], 0, 0])

    check("tag-never-used", 0, 3)
    s.cmd("tag @e[tag=sel_m1] add sel_unique")
    check("tag-first-add", 1, 2)
    s.cmd("tag @e[tag=sel_m1] remove sel_unique")
    check("tag-removed", 0, 3)
    s.cmd("tag @e[tag=sel_m2] add sel_unique")
    check("tag-added-again", 1, 2)
    s.cmd("kill @e[tag=sel_m2]")
    check("tagged-entity-removed", 0, 2, not_ghost=2, tagged=2)
    _summon_subject(s, "sel_t", "sel_nbt", "sel_unique")
    check("tag-loaded-from-summon-nbt", 1, 2, nbt=1)
    s.cmd('data merge entity @e[tag=sel_m3,limit=1] {Tags:["sel_t","sel_merged","sel_unique"]}')
    check("tags-replaced-by-data-merge", 2, 1, nbt=1, merged=1)


def _scores(s):
    for index in (1, 2, 3):
        _summon_subject(s, "sel_t", f"sel_s{index}")

    def check(label, **values):
        expected = _score_values(**values)
        _check(s, label, "scores", expected, [2, expected["ab"], 0])

    def set_score(subject, objective, value):
        s.cmd(f"scoreboard players set @e[tag=sel_s{subject}] {objective} {value}")

    check("score-objectives-missing")
    for objective in ("sel_a", "sel_b"):
        s.cmd(f"scoreboard objectives add {objective} dummy")
    check("score-objectives-empty")
    s.cmd("scoreboard players set #fake sel_a 5")
    check("score-held-by-no-entity")
    set_score(1, "sel_a", 1)
    check("score-first", a=1, tagged=1)
    set_score(1, "sel_b", 0)
    set_score(2, "sel_a", 1)
    set_score(3, "sel_a", 0)
    check("score-multiple-zero-and-unset", a=2, zero=1, ab=1, tagged=3)
    set_score(1, "sel_b", 1)
    check("score-second-objective-changed", a=2, zero=1, tagged=3)
    set_score(2, "sel_b", 0)
    s.cmd("scoreboard players add @e[tag=sel_s3] sel_a 2")
    check("score-changed", a=3, ab=1, tagged=3)
    s.cmd("scoreboard players reset @e[tag=sel_s2] sel_a")
    check("score-one-reset", a=2, tagged=2)
    s.cmd("scoreboard players reset * sel_a")
    check("score-all-reset")
    set_score(2, "sel_a", 7)
    check("score-after-reset", a=1, ab=1, tagged=1)
    s.cmd("scoreboard objectives remove sel_a")
    check("score-objective-removed")
    s.cmd("scoreboard objectives add sel_a dummy")
    check("score-objective-recreated")
    set_score(1, "sel_a", 4)
    set_score(1, "sel_b", 0)
    check("score-after-recreate", a=1, ab=1, tagged=1)


def _reload(s):
    # After a cold start the tags and scores exist only as loaded from disk.
    s.cmd("tick unfreeze")
    s.restart()
    s.force(-16, 0, 47, 47)
    s.until(lambda: s.count("type=minecraft:marker") == 7, "saved markers loaded")
    s.cmd("tick freeze")
    _check(s, "tags-loaded-from-disk", "tags", _tag_values(2, 4, nbt=1, merged=1, not_ghost=6, tagged=6), [2, 1, 0])
    _check(s, "scores-loaded-from-disk", "scores", _score_values(a=1, ab=1, tagged=1), [2, 1, 0])


def _orders(s, label, **expected):
    selected = {}
    for name in _ORDERS:
        s.cmd(f"function stability_sel:order_{name}")
        selected[name] = [int(value) for value in re.findall(r"\d+", s.data(_PROBES, "order"))]
    s.observe(label, selected, expected)


def _types(s):
    full = {"all": 12, "by_tag": 12, "not_type": 3, "arrows": 2, "scored": 3, "ghost": 0, "filler": 0,
            "snowball": 1}
    s.cmd("scoreboard objectives add sel_id dummy")
    s.cmd("function stability_sel:arm")
    _check(s, "type-tag-few-entities", "types", full, [2, 1, 12])
    s.cmd("function stability_sel:fill")
    _check(s, "type-tag-over-1024-entities", "types", {**full, "filler": 1100}, [2, 1, 12])
    _orders(s, "sorted-limited", first=[1, 2, 3, 4], nearest=[6, 2, 9, 4], furthest=[7, 3, 10],
            filtered=[6, 9, 4], negated=[3, 5])

    # The farm: every pulse takes exactly the nearest projectile and marks its column.
    for _ in range(4):
        s.cmd(f"setblock -1 {_Y} {_HARVEST_Z} minecraft:redstone_block")
        s.step(4)
        s.cmd(f"setblock -1 {_Y} {_HARVEST_Z} minecraft:air")
    s.observe("farm-harvested-columns",
              [s.test(f"if block {3 * slot} 79 20 minecraft:gold_block") for slot in range(1, 13)],
              [True] * 4 + [False] * 8)
    _check(s, "type-tag-after-harvest", "types",
           {**full, "all": 8, "by_tag": 8, "arrows": 1, "scored": 2, "filler": 1100, "snowball": 0}, [2, 1, 8])
    _orders(s, "sorted-limited-after-harvest", first=[1, 3, 5, 7], nearest=[8, 11, 1, 12], furthest=[7, 3, 10],
            filtered=[8, 5, 7], negated=[3, 5])


def run(s):
    s.force(-16, 0, 47, 47)
    s.fill("minecraft:stone", -1, _Y - 1, 1, 2, _Y - 1, _HARVEST_Z + 1)
    s.cmd("scoreboard objectives add sel_out dummy")
    for z, selector in _SENSORS.items():
        _rig(s, z, f"execute as {selector} run scoreboard players add #noise sel_out 1")
    _rig(s, _HARVEST_Z, f"execute positioned {_ORIGIN} as @e[type=#minecraft:impact_projectiles,sort=nearest,"
                        "limit=1] at @s run function stability_sel:harvest")
    s.cmd("tick freeze")
    _tags(s)
    _scores(s)
    _reload(s)
    _types(s)
    s.cmd("tick unfreeze")
