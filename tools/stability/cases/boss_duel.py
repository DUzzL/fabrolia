"""Fight a real Wither and Ender Dragon while a distant clock moves items in the same Overworld."""

CLIENTS = 2
DURATION = 200
EARLY = (24, 64)
LATE = (144, 184)
SAMPLES = EARLY + LATE + (DURATION,)
OBJ = "boss_duel"
ITEM = "minecraft:copper_ingot"
STOCK = 64
COOLDOWN = 400

CLOCK_X, CLOCK_Y, CLOCK_Z = 2052, 70, 24
ARENA_Y = 67
DRAGON_START = "0.5 82 0.5"
DRAGON = "type=minecraft:ender_dragon,tag=duel_dragon"
WITHER = "type=minecraft:wither,tag=duel_wither"
BOSSES = {"wither": WITHER, "dragon": DRAGON}


def _clock_pos(x, z):
    return f"{CLOCK_X + x} {CLOCK_Y} {CLOCK_Z + z}"


SEED = _clock_pos(-1, 0)
DROPPER = _clock_pos(6, 0)
BARREL = _clock_pos(7, 0)

# Record first sightings in game ticks, not projectile counts or exact damage.
# A skull's owner must be the Wither, and its native target must be the dragon.
EVIDENCE = {
    "targeted": f"as @e[{WITHER},distance=0..] on target if entity @s[{DRAGON}]",
    "fired": (f"as @e[type=minecraft:wither_skull,distance=0..] on origin if entity @s[{WITHER}] "
              f"on target if entity @s[{DRAGON}]"),
    "contact": f"as @e[{WITHER},distance=0..] on attacker if entity @s[{DRAGON}]",
    "flight": f"positioned {DRAGON_START} if entity @e[{DRAGON},distance=1..]",
}


def _pack():
    functions = {
        "start": [
            f"execute store result score #start {OBJ} run time query gametime",
            f"scoreboard players set #both {OBJ} 0",
            *(f"scoreboard players set #{event} {OBJ} 0" for event in EVIDENCE),
            # Phase 0 starts native flight. The Wither starts in the dragon's
            # first pass, without its pre-combat charge. No portals are present;
            # cooldown decay lets snapshots detect if either boss stops ticking.
            f'summon minecraft:ender_dragon {DRAGON_START} '
            f'{{Tags:["duel_dragon"],DragonPhase:0,Rotation:[0f,0f],PortalCooldown:{COOLDOWN}}}',
            f'summon minecraft:wither 0.5 82 -5.0 {{Tags:["duel_wither"],Invul:0,PortalCooldown:{COOLDOWN}}}',
            f"setblock {SEED} minecraft:redstone_block",
            "schedule function boss_duel:release 2t replace",
            "schedule function boss_duel:probe 1t replace",
            f"schedule function boss_duel:finish {DURATION}t replace",
        ],
        "release": [f"setblock {SEED} minecraft:air"],
        "probe": [
            f"execute store result score #elapsed {OBJ} run time query gametime",
            f"scoreboard players operation #elapsed {OBJ} -= #start {OBJ}",
            f"execute if entity @e[{WITHER},distance=0..] if entity @e[{DRAGON},distance=0..] "
            f"run scoreboard players add #both {OBJ} 1",
            *(f"execute if score #{event} {OBJ} matches 0 {condition} "
              f"run scoreboard players operation #{event} {OBJ} = #elapsed {OBJ}"
              for event, condition in EVIDENCE.items()),
            *(f"execute if score #elapsed {OBJ} matches {tick} run function boss_duel:sample_{tick}"
              for tick in SAMPLES),
            f"execute if score #elapsed {OBJ} matches 1..{DURATION - 2} run schedule function boss_duel:probe 1t replace",
        ],
        "finish": [
            # Observe the 200th completed tick before any cleanup damage.
            "function boss_duel:probe",
            *(f"execute store result score #{boss}_health {OBJ} "
              f"run data get entity @e[{selector},distance=0..,limit=1] Health 100"
              for boss, selector in BOSSES.items()),
            f"kill @e[{DRAGON},distance=0..]",
            f"kill @e[{WITHER},distance=0..]",
            f"setblock {_clock_pos(2, 0)} minecraft:air",
            f"scoreboard players set #done {OBJ} 1",
        ],
    }
    for tick in SAMPLES:
        functions[f"sample_{tick}"] = [
            *(f"execute store result score #{label}_{tick} {OBJ} if items block {pos} container.* {ITEM}"
              for label, pos in (("stock", DROPPER), ("delivered", BARREL))),
            *(f"execute store result score #{boss}_{tick} {OBJ} "
              f"run data get entity @e[{selector},distance=0..,limit=1] PortalCooldown"
              for boss, selector in BOSSES.items()),
        ]
    return {f"data/boss_duel/function/{name}.mcfunction": "\n".join(lines) + "\n"
            for name, lines in functions.items()}


PACK = _pack()


def _build_clock(s):
    s.fill("minecraft:stone", CLOCK_X - 1, CLOCK_Y - 1, CLOCK_Z,
           CLOCK_X + 10, CLOCK_Y - 1, CLOCK_Z + 4)
    # Four delay-three repeaters circulate one pulse clockwise. The block
    # state's facing is its input side. The east branch drives the dropper.
    inputs = {(2, 0): "west", (4, 2): "north", (2, 4): "east", (0, 2): "south"}
    for z in range(5):
        for x in range(5):
            if x not in (0, 4) and z not in (0, 4):
                continue
            facing = inputs.get((x, z))
            block = f"repeater[facing={facing},delay=3]" if facing else "redstone_wire"
            s.cmd(f"setblock {_clock_pos(x, z)} minecraft:{block}")
    s.cmd(f"setblock {_clock_pos(5, 0)} minecraft:redstone_wire")
    s.cmd(f"setblock {BARREL} minecraft:barrel")
    s.cmd(f"setblock {DROPPER} minecraft:dropper[facing=east]")
    s.cmd(f"item replace block {DROPPER} container.0 with {ITEM} {STOCK}")
    s.check(s.test(f"if block {DROPPER} minecraft:dropper[triggered=false] "
                   f"if items block {DROPPER} container.0 {ITEM}[count~{STOCK}] "
                   f"unless items block {BARREL} container.* {ITEM}"), "Clock was not idle and stocked")


def prepare(s):
    arena, remote = s.names
    # Creative anchors keep two areas ticking without giving either boss an
    # alternate living target. All positions are in the Overworld.
    for player in s.names:
        s.cmd(f"gamemode creative {player}")
    s.move(arena, 8, 8, -63)
    s.move(remote, CLOCK_X + 10, CLOCK_Z + 2, -63)
    s.until_ticks(lambda: s.test(f"if loaded -48 {ARENA_Y} -48 if loaded 47 {ARENA_Y} 47 "
                                 f"if loaded {SEED} if loaded {BARREL}"), "Duel and remote chunks to load", 300)
    s.fill("minecraft:obsidian", -48, ARENA_Y, -48, 47, ARENA_Y, 47)
    _build_clock(s)
    s.move(arena, 8, 8, ARENA_Y + 1)
    s.move(remote, CLOCK_X + 10, CLOCK_Z + 2, CLOCK_Y)
    if s.profile != "vanilla":
        def split():
            clocks = s.clocks()
            return arena in clocks and remote in clocks and clocks[arena][0] != clocks[remote][0]
        s.until_ticks(split, "Separate player islands for the arena and clock", 300)

    s.cmd(f"scoreboard objectives add {OBJ} dummy")
    s.cmd(f"scoreboard players set #done {OBJ} 0")


def start(s):
    # Start and finish inside world ticks so the combat window does not depend
    # on how quickly RCON can sample or issue commands.
    s.cmd("schedule function boss_duel:start 1t replace")


def finish(s):
    s.until_ticks(lambda: s.test(f"if score #done {OBJ} matches 1"), "The 200-tick duel to finish", DURATION + 1)

    started = s.score("#start", OBJ)
    elapsed = s.score("#elapsed", OBJ)
    both = s.score("#both", OBJ)
    health = {boss: s.score(f"#{boss}_health", OBJ) for boss in BOSSES}
    cooldown = {boss: {tick: s.score(f"#{boss}_{tick}", OBJ) for tick in SAMPLES} for boss in BOSSES}
    events = {event: s.score(f"#{event}", OBJ) for event in EVIDENCE}
    stock = {tick: s.score(f"#stock_{tick}", OBJ) for tick in SAMPLES}
    delivered = {tick: s.score(f"#delivered_{tick}", OBJ) for tick in SAMPLES}
    s.note("duel-details", start=started, duration=elapsed, both_alive=both, health_hundredths=health,
           first_evidence_ticks=events, stock=stock, delivered=delivered, portal_cooldowns=cooldown)
    s.observe("duel-duration", elapsed, DURATION)
    s.observe("duel-both-alive-each-tick", both, DURATION)
    s.observe("duel-boss-ticks", {name: COOLDOWN - values[DURATION] for name, values in cooldown.items()},
              {"wither": DURATION, "dragon": DURATION})
    s.observe("duel-bosses-alive-at-cutoff", {boss: hp > 0 for boss, hp in health.items()},
              {"wither": True, "dragon": True})
    # The dragon need not lose HP from a skull. Its own movement and the
    # dragon-attributed damage on the Wither independently prove active AI.
    s.observe("duel-native-engagement", {event: tick > 0 for event, tick in events.items()},
              {event: True for event in EVIDENCE})
    for phase, (first, last) in (("early", EARLY), ("late", LATE)):
        s.observe(f"duel-overlap-{phase}", {
            "clock-delivered-more": 0 < delivered[first] < delivered[last],
            **{boss: 0 < values[last] < values[first] < COOLDOWN for boss, values in cooldown.items()},
        }, {"clock-delivered-more": True, "wither": True, "dragon": True})
    s.observe("duel-clock-stock-conserved", [stock[tick] + delivered[tick] for tick in SAMPLES],
              [STOCK] * len(SAMPLES))
    return started, started + elapsed
