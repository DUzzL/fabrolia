"""A ridden End portal must not abort the server's player connection tick.

DUzzL 3.3.0-pre3 (f9bda7f, e7916e9) fixes the fatal
"MAIN_SYNC entity changed level/runtime before claim" on a listener tick:
while Main waited for a busy island, its lent minecart tick carried the
Main-owned rider into the End. The listener must follow that level change.
https://github.com/DUzzL/fabrolia/releases/tag/f_3.3.0-pre3
"""

CLIENTS = 1
FIXES = ("f9bda7f", "e7916e9")

OVERWORLD = "minecraft:overworld"
END = "minecraft:the_end"
CART = "type=minecraft:minecart,tag=end_cart"
VILLAGERS = "type=minecraft:villager,tag=end_cart_load,x=80,y=43,z=16,dx=15,dy=2,dz=15"
POPULATION = 14 * 14
SWITCH = "81 49 18"
ACK = "end_cart_ack"


def _build_source(s):
    s.force(80, 16, 95, 31)
    s.rule("max_entity_cramming", "0")

    # The pen and the complete approach share one chunk. Populate it before
    # creating any cart so real AI villagers precede every cart in tick order.
    s.fill("minecraft:stone", 80, 42, 16, 95, 42, 31)
    for x in (80, 95):
        s.fill("minecraft:stone", x, 43, 16, x, 45, 31)
    for z in (16, 31):
        s.fill("minecraft:stone", 81, 43, z, 94, 45, z)
    spawner = (
        'minecraft:command_block{TrackOutput:0b,Command:'
        '\'summon minecraft:villager ~ ~4 ~ {Tags:["end_cart_load"]}\'}'
    )
    s.fill(spawner, 81, 39, 17, 94, 39, 30)
    s.fill("minecraft:redstone_block", 81, 38, 17, 94, 38, 30)
    s.until(lambda: s.count(VILLAGERS) == POPULATION, "villagers to populate the source chunk")
    s.fill("minecraft:air", 81, 38, 17, 94, 39, 30)

    # A solid stop behind the first rail pushes a stationary cart forward
    # when that rail is powered. The running cart falls off into portal blocks.
    s.fill("minecraft:stone", 80, 49, 18, 87, 49, 19)
    s.cmd("setblock 80 50 18 minecraft:stone")
    s.fill("minecraft:powered_rail[shape=east_west]", 81, 50, 18, 87, 50, 18)
    s.fill("minecraft:stone", 88, 48, 17, 95, 48, 19)
    s.fill("minecraft:end_portal", 88, 49, 17, 95, 49, 19)


def run(s):
    (rider,) = s.names
    # Preload the landing chunks and extend the vanilla platform floor, so a
    # rolling arrival has room and need not be sampled at its spawn coordinates.
    s.cmd(f"execute in {END} run forceload add 90 -10 110 10")
    s.until(
        lambda: s.test(f"in {END} if loaded 90 48 -10 if loaded 90 48 10 "
                       "if loaded 110 48 -10 if loaded 110 48 10"),
        "End arrival area to load",
    )
    s.cmd(f"execute in {END} run fill 90 48 -10 110 48 10 minecraft:obsidian")
    _build_source(s)

    s.cmd(f"scoreboard objectives add {ACK} trigger")
    s.cmd(f"scoreboard players set {rider} {ACK} 0")
    riding = f"on vehicle if entity @s[{CART}]"
    mounted = f"as {rider} at @s if dimension {OVERWORLD} {riding}"
    arrived = (f"as {rider} at @s if dimension {END} "
               f"if entity @e[{CART},distance=..4] {riding}")
    attempts = 3 * s.rounds
    for trip in range(1, attempts + 1):
        s.cmd(f"execute in {OVERWORLD} run tp {rider} 81.5 50 19.5")
        s.cmd('summon minecraft:minecart 81.5 50.0625 18.5 {Tags:["end_cart"]}')
        s.cmd(f"ride {rider} mount @e[{CART},limit=1]")
        s.check(s.test(mounted), f"crossing {trip}: rider did not mount before launch")
        s.cmd(f"scoreboard players enable {rider} {ACK}")
        s.cmd(f"setblock {SWITCH} minecraft:redstone_block")
        s.until(lambda: s.test(arrived), f"crossing {trip}: mounted rider and cart to arrive in the End")

        # A new command from the actual rider exercises the connection after
        # handoff. RCON alone would not prove the player's listener survived.
        s.packet(rider, "command", command=f"trigger {ACK} add 1")
        ack = s.until(lambda: n if (n := s.score(rider, ACK)) >= trip else None,
                      f"crossing {trip}: the rider's End command to execute")
        s.observe(f"end-cart-crossing-{trip}",
                  {"mounted-in-end": s.test(arrived), "carts": s.count(CART), "ack": ack},
                  {"mounted-in-end": True, "carts": 1, "ack": trip})
        if trip < attempts:
            s.cmd(f"execute in {END} run kill @e[{CART},distance=0..]")
            s.cmd(f"setblock {SWITCH} minecraft:stone")

    s.observe("source-villagers", s.count(VILLAGERS), POPULATION)
