"""Dropped-item conservation, contested pickup, and entity tick admission.

Exercise merges across loaded chunks, the age-6000 despawn boundary, and a
live passenger subtree whose vehicle expires during its tick. Cover 4568fb4:
Peaceful must despawn a hostile passenger as well as a free-standing hostile.
Two dense streams cross chunk and vertical section boundaries in opposite
directions; each item must move and advance its timers exactly once per step.
"""

CLIENTS = 0
FIXES = ("4568fb4",)


def _stack(count, variant=None, kind="cobblestone"):
    components = (
        f',components:{{"minecraft:custom_data":{{stability_variant:{variant}}}}}'
        if variant is not None else ""
    )
    return f'{{id:"minecraft:{kind}",count:{count}{components}}}'


def _item(tag, *, count=1, age=0, delay=0, variant=None, kind="cobblestone",
          dx=0.0, dy=0.0, passenger=None):
    passengers = f",Passengers:[{passenger}]" if passenger is not None else ""
    return (
        f'{{id:"minecraft:item",Tags:["{tag}"],NoGravity:1b,'
        f'Motion:[{dx}d,{dy}d,0.0d],Age:{age}s,PickupDelay:{delay}s,'
        f'Item:{_stack(count, variant, kind)}{passengers}}}'
    )


def _drop(s, x, y, z, tag, **attrs):
    s.cmd(f"summon minecraft:item {x} {y} {z} {_item(tag, **attrs)}")


def _target(tag):
    return f"@e[tag={tag},limit=1]"


def _field(s, tag, path):
    return s.data(f"entity {_target(tag)}", path)


def _age(s, tag):
    return int(_field(s, tag, "Age").removesuffix("s"))


def _delay(s, tag):
    return int(_field(s, tag, "PickupDelay").removesuffix("s"))


def _drops(s, tag, filters=""):
    return s.count(f"type=minecraft:item,tag={tag}{filters}")


def _merges(s):
    merged = "stability_merge"
    _drop(s, -0.1875, 80.5, 8.5, merged, count=13, age=900, variant=17)
    # The smaller stack supplies *both* timers; merely retaining the surviving
    # stack's state would expire the merged item early and allow early pickup.
    _drop(s, 0.1875, 80.5, 8.5, merged, count=8, age=13, delay=47, variant=17)

    # Each row is two in-range stacks: (count, age, pickup delay, component).
    controls = (
        ("components", (5, 0, 0, 1), (7, 0, 0, 2)),
        ("capacity", (40, 0, 0, None), (32, 0, 0, None)),
        ("never-pick-up", (5, 0, 0, None), (7, 0, 32767, None)),
        ("never-despawn", (5, 0, 0, None), (7, -32768, 0, None)),
    )
    for i, (reason, west, east) in enumerate(controls):
        for x, (count, age, delay, variant) in ((-0.1875, west), (0.1875, east)):
            _drop(s, x, 80.5, 10.5 + 2 * i, f"stability_no_merge_{reason}",
                  count=count, age=age, delay=delay, variant=variant)

    # Motionless midair drops first check their neighbours on their 40th tick.
    s.step(39)
    s.observe("eligible-pair-remains-before-merge-scan", _drops(s, merged), 2)
    s.observe("pair-received-39-ticks", [
        _drops(s, merged, ",nbt={Age:939s}"),
        _drops(s, merged, ",nbt={Age:52s,PickupDelay:8s}"),
    ], [1, 1])
    s.step()
    s.observe("cross-chunk-merge-conserves-stack", {
        "entities": _drops(s, merged),
        "full-merged-stack": _drops(s, merged, f",nbt={{Item:{_stack(21, 17)}}}"),
    }, {"entities": 1, "full-merged-stack": 1})

    for reason, west, east in controls:
        tag = f"stability_no_merge_{reason}"
        intact = 0
        for count, age, delay, variant in (west, east):
            elapsed_age = -32768 if age == -32768 else 40
            intact += _drops(s, tag, f",nbt={{Age:{elapsed_age}s,PickupDelay:{delay}s,"
                                  f"Item:{_stack(count, variant)}}}")
        s.observe(f"merge-blocked-by-{reason}", [_drops(s, tag), intact], [2, 2])

    delay = _delay(s, merged)
    # The donor can be visited before or after the receiver on the merge tick.
    # Don't compare that ordering-dependent value across servers.
    s.check(6 <= delay <= 8, f"Merged item lost the longer pickup delay: {delay}")
    s.observe("merged-stack-inherits-younger-age", _age(s, merged), 53)
    s.step()
    s.observe("merged-stack-continues-ticking",
              [_age(s, merged), _delay(s, merged) - delay], [54, -1])
    s.step(8)
    s.observe("merged-pickup-delay-stops-at-zero", _delay(s, merged), 0)


def _pickup(s):
    s.rule("mob_griefing", "true")
    mobs = "type=minecraft:husk,tag=stability_looter"
    for x in (-0.5, 0.5):
        s.cmd(f'summon minecraft:husk {x} 80.5 24.5 {{Tags:["stability_looter"],'
              'NoAI:1b,NoGravity:1b,PersistenceRequired:1b,CanPickUpLoot:1b}')
    ready = "stability_pickup"
    blocked = "stability_no_pickup"
    _drop(s, 0.0, 80.5, 24.5, ready, kind="iron_sword", delay=2)
    _drop(s, 0.0, 80.5, 24.5, blocked, kind="iron_sword", delay=32767)
    equipped = mobs + ',nbt={equipment:{mainhand:{id:"minecraft:iron_sword"}}}'

    s.step()
    s.observe("loot-is-ineligible-before-delay-elapses", {
        "looters": s.count(mobs),
        "sword-with-delay-one": _drops(s, ready, ",nbt={PickupDelay:1s}"),
        "equipped": s.count(equipped),
    }, {"looters": 2, "sword-with-delay-one": 1, "equipped": 0})
    # Either husk may run before the item on the zero-delay tick. By the next
    # complete tick the sword must exist in exactly one hand, not on the floor.
    s.step(2)
    s.observe("competing-mobs-pick-up-one-sword-once", {
        "equipped": s.count(equipped),
        "unclaimed": _drops(s, ready),
        "still-forbidden": _drops(s, blocked, ",nbt={PickupDelay:32767s}"),
    }, {"equipped": 1, "unclaimed": 0, "still-forbidden": 1})


def _mounted(s, rider, vehicle=None):
    parent = "@s" if vehicle is None else f"@s[tag={vehicle}]"
    return s.test(f"as {_target(rider)} on vehicle if entity {parent}")


def _passengers(s):
    root, middle, leaf = "stability_vehicle", "stability_rider", "stability_nested_rider"
    subtree = _item(middle, age=100, passenger=_item(leaf, age=200))
    _drop(s, -0.375, 80.5, 36.5, root, age=5997, delay=32767, dx=0.75, passenger=subtree)

    s.step(2)
    s.observe("mounted-chain-ticks-once-per-step", [_age(s, tag) for tag in (root, middle, leaf)],
              [5999, 102, 202])
    s.observe("nested-riders-follow-moving-root", {
        "links": [_mounted(s, middle, root), _mounted(s, leaf, middle)],
        "x": [round(float(_field(s, tag, "Pos[0]").removesuffix("d")), 4)
              for tag in (root, middle, leaf)],
    }, {"links": [True, True], "x": [1.11, 1.11, 1.11]})

    s.step()
    s.observe("item-despawns-at-age-6000", _drops(s, root), 0)
    s.observe("expiring-vehicle-detaches-direct-rider-only",
              [_mounted(s, middle), _mounted(s, leaf, middle)], [False, True])
    middle_age, leaf_age = _age(s, middle), _age(s, leaf)
    # On the removal tick the new root may already have been visited as a
    # passenger. Either way its subtree must stay together without extra ticks.
    increments = (middle_age - 102, leaf_age - 202)
    s.check(increments in ((0, 0), (1, 1)), f"Rider ticks on removal step: {increments}")
    s.step()
    s.observe("surviving-subtree-resumes-root-ticking",
              [_age(s, middle) - middle_age, _age(s, leaf) - leaf_age], [1, 1])


def _peaceful(s):
    rider, loose, carrier = "stability_hostile_rider", "stability_hostile_root", "stability_cart"
    husk = 'NoAI:1b,NoGravity:1b,PersistenceRequired:1b'
    s.cmd(f'summon minecraft:minecart 2.5 80.5 28.5 {{Tags:["{carrier}"],NoGravity:1b,'
          f'Passengers:[{{id:"minecraft:husk",Tags:["{rider}"],{husk}}}]}}')
    s.cmd(f'summon minecraft:husk 5.5 80.5 28.5 {{Tags:["{loose}"],{husk}}}')
    s.step()
    s.check(_mounted(s, rider, carrier) and s.count(f"tag={loose}") == 1,
            "The Peaceful probe did not start with both a mounted and a free husk")
    s.cmd("difficulty peaceful")
    s.step()
    s.observe("peaceful-despawn-includes-hostile-passengers",
              [s.count(f"tag={tag}") for tag in (rider, loose, carrier)], [0, 0, 1])
    s.cmd("difficulty normal")


def _dense_batch(s, round_number):
    streams = ((1, "stability_dense_east"), (-1, "stability_dense_west"))
    size = 16
    for direction, tag in streams:
        for variant in range(size):
            _drop(s, -0.375 * direction, 96.0 - 0.375 * direction, 44.5, tag,
                  age=100, delay=12, variant=variant, dx=0.75 * direction, dy=0.75 * direction)

    # Cross x=0 and y=96 simultaneously. At tick one the displacement is 0.75;
    # the second displacement is 0.735 after air drag. A spatial selector
    # checks the migrated index as well as position, not just the global list.
    for tick, offset in enumerate((0.375, 1.11), 1):
        s.step()
        state = {}
        for direction, tag in streams:
            x = direction * offset
            correct = _drops(s, tag, f",x={x},y={96.0 + x},z=44.5,distance=..0.001,"
                                    f"nbt={{Age:{100 + tick}s,PickupDelay:{12 - tick}s}}")
            state[tag] = {"entities": _drops(s, tag), "position-and-timers": correct}
        s.observe(f"dense-section-crossing-{round_number}-step-{tick}", state,
                  {tag: {"entities": size, "position-and-timers": size} for _, tag in streams})

    for _, tag in streams:
        s.cmd(f"kill @e[type=minecraft:item,tag={tag}]")


def run(s):
    s.force(-16, 8, 15, 47)
    # A ticket being readable does not prove that the section is already
    # ticking. Require live timers on both sides before counting exact steps.
    for i, x in enumerate((-0.5, 0.5)):
        _drop(s, x, 60, 8, f"clock{i}", age=10, variant=i)
    s.until(lambda: min(_age(s, tag) for tag in ("clock0", "clock1")) > 10, "Inactive item sections")
    s.cmd("tick freeze")
    start = [_age(s, tag) for tag in ("clock0", "clock1")]
    s.step()
    s.observe("one-step-both-sections", [_age(s, f"clock{i}") - t for i, t in enumerate(start)], [1, 1])
    _merges(s)
    _pickup(s)
    _passengers(s)
    _peaceful(s)
    for round_number in range(1, s.rounds + 1):
        _dense_batch(s, round_number)
    s.cmd("tick unfreeze")
