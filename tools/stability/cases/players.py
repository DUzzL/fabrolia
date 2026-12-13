"""Real players keep ticking and keep their state across island and login changes.

A temporary bridge merges two player-held bases and removing it splits them
again, without stopping either base's scheduled work. Once split, repeated
same-level teleports between the anchored bases exercise 6b71921: a stale
region index let both the old and new owners tick a player, fail-stopping A5.
Logout while these bases are still active exercises player removal and saving;
rejoining must restore the last destination, inventory, tags, and live effects.
"""

CLIENTS = 4
FIXES = ("6b71921",)

WEST, BRIDGE, EAST = 8, 520, 1032
Y, Z = -63, 24
PADS = ((WEST, "west_timer"), (EAST, "east_timer"))
EFFECT = 'active_effects[{id:"minecraft:glowing"}].duration'


def _start_pulses(s):
    # Command blocks in one dimension explicitly couple their islands. Use
    # uncollectable item ages as independent clocks, including during logout.
    for x, tag in PADS:
        s.force(x, Z, x, Z)
        s.cmd(f'summon item {x+.5} {Y} {Z-3} '
              f'{{Item:{{id:"minecraft:paper",count:1}},PickupDelay:32767s,Tags:["{tag}"]}}')


def _positioned(s, seats, layout):
    return s.test(" ".join(f"if entity @a[name={name},x={x + .5},y={Y},"
                           f"z={seats[name] + .5},distance=..0.1]" for name, x in layout.items()))


def _island_progress(s, phase, groups):
    if s.profile == "vanilla":
        return {}

    expected = {frozenset(group) for group in groups}
    if len(groups) == 1:
        # The verbose clock rows truncate player labels after three names.
        # Use the uncapped membership report for the four-player merge.
        def merged():
            reply = s.cmd(f"fabrolia regions player {groups[0][0]}")
            for line in reply.splitlines():
                key, sep, names = line.strip().partition(": ")
                if sep and key == "Players on it":
                    return set(names.split(", ")) == set(groups[0])
            return False

        s.until(merged, f"{phase}: all four players did not share one island")

    def snapshot():
        return {name: reading for name, reading in s.clocks().items() if name in s.names}

    def partition(readings):
        by_handle = {}
        for name, (handle, _) in readings.items():
            by_handle.setdefault(handle, set()).add(name)
        return {frozenset(group) for group in by_handle.values()}

    def settled():
        readings = snapshot()
        actual = partition(readings)
        if (len(actual) == 1 if len(groups) == 1 else actual == expected):
            return readings
        return None

    first = s.until(settled, f"{phase}: no active island partition for {groups}")
    handles = {name: handle for name, (handle, _) in first.items()}

    def advanced():
        now = snapshot()
        s.check({name: handle for name, (handle, _) in now.items()} == handles,
                f"{phase}: island ownership changed during progress check: {first} -> {now}")
        for name, (_, tick) in now.items():
            s.check(tick >= first[name][1], f"{phase}: {name}'s island tick ran backward")
        return all(tick > first[name][1] for name, (_, tick) in now.items())

    s.until(advanced, f"{phase}: not every occupied island advanced from {first}")
    return handles


def _durations(s, names):
    return [int(s.data(f"entity {name}", EFFECT)) for name in names]


def _timer_progress(s, phase, names):
    def read():
        ages = [int(s.data(f"entity @e[type=item,tag={tag},limit=1]", "Age").removesuffix("s")) for _, tag in PADS]
        return ages, _durations(s, names)

    pulses, effects = read()

    def advanced():
        updated_pulses, updated_effects = read()
        s.check(all(new >= old for old, new in zip(pulses, updated_pulses)),
                f"{phase}: a base timer reset: {pulses} -> {updated_pulses}")
        s.check(all(0 < new <= old for old, new in zip(effects, updated_effects)),
                f"{phase}: a player effect expired or reset: {effects} -> {updated_effects}")
        progress = [new > old for old, new in zip(pulses, updated_pulses)]
        progress += [new < old for old, new in zip(effects, updated_effects)]
        return progress if all(progress) else None

    expected = [True] * (len(PADS) + len(names))
    s.observe(f"{phase}-timers", s.until(advanced, f"{phase}: a base or player timer stalled"), expected)


def _cargo(s, phase, counts):
    actual = []
    for i, (name, _) in enumerate(counts.items(), 1):
        count = int(s.data(f"entity {name}", "Inventory[{Slot:0b}].count"))
        marked = s.test(f"if entity @a[name={name},tag=life_cargo_{i}] "
                        f"if items entity {name} hotbar.0 minecraft:emerald")
        actual.append([count, marked])
    s.observe(f"{phase}-cargo", actual, [[count, True] for count in counts.values()])


def run(s):
    west, east, courier, returner = s.names
    seats = {name: Z + i * 2 for i, name in enumerate(s.names)}
    counts = {name: i + 2 for i, name in enumerate(s.names)}
    _start_pulses(s)
    for i, (name, count) in enumerate(counts.items(), 1):
        s.move(name, WEST, z=seats[name], y=Y)
        s.cmd(f"item replace entity {name} hotbar.0 with minecraft:emerald {count}")
        s.cmd(f"tag {name} add life_cargo_{i}")
    s.cmd("effect give @a minecraft:glowing 1200 0 true")
    _cargo(s, "before-transfer", counts)

    def phase(label, layout, groups):
        s.observe(f"{label}-positions", _positioned(s, seats, layout), True)
        handles = _island_progress(s, label, groups)
        _timer_progress(s, label, s.names)
        return handles

    split = {west: WEST, east: EAST, courier: WEST, returner: EAST}
    groups = ((west, courier), (east, returner))
    for name in (east, returner):
        s.move(name, EAST, z=seats[name], y=Y)
    phase("remote-split", split, groups)

    # At view/simulation distance six, the midpoint's chunks bridge the
    # gap; the two anchors and their timers never move.
    s.move(courier, BRIDGE, z=seats[courier], y=Y)
    phase("bridge-merge", {**split, courier: BRIDGE}, (tuple(s.names),))
    s.move(courier, WEST, z=seats[courier], y=Y)
    anchors = phase("second-split", split, groups)

    # Cross both directions in each wave, leaving an anchor in each already
    # ticking destination. Give the player turns a game tick before reversing.
    swapped = {**split, courier: EAST, returner: WEST}
    for wave in range(24 * s.rounds + 1):
        layout = swapped if wave % 2 == 0 else split
        for name in (courier, returner):
            s.move(name, layout[name], z=seats[name], y=Y)
        s.wait_ticks(1)
        s.check(_positioned(s, seats, layout), f"teleport wave {wave + 1}: a player missed their seat")

    swapped_groups = ((west, returner), (east, courier))
    after = phase("anchored-transfers", swapped, swapped_groups)
    if anchors:
        s.check(all(anchors[name] == after[name] for name in (west, east)),
                f"the anchored islands changed during transfers: {anchors} -> {after}")
    _cargo(s, "after-transfer", counts)

    # Make a last edit on the destination with no save-all before logout.
    counts[courier] += 11
    s.cmd(f"item replace entity {courier} hotbar.0 with minecraft:emerald {counts[courier]}")
    s.cmd(f"tag {courier} add life_delivered")
    before_logout = _durations(s, s.names)
    s.disconnect()
    _timer_progress(s, "while-offline", ())
    s.observe("no-players-after-active-logout", s.count("type=player"), 0)
    s.connect()

    # Do not teleport, re-tag or restore cargo after login.
    _cargo(s, "after-rejoin", counts)
    s.observe("destination-tag-restored", s.test(f"if entity @a[name={courier},tag=life_delivered]"), True)
    durations = _durations(s, s.names)
    s.observe("effect-continuity", [0 < new <= old for old, new in zip(before_logout, durations)],
              [True] * CLIENTS)
    phase("rejoined", swapped, swapped_groups)
