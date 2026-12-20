"""a9611bf: a same-level teleport can leave a player's menu or delayed break on
another running island. Closing the barrel or completing the break must still
work at the old position without an ownership failure, lost items or duplicates.
"""

CLIENTS = 3
FIXES = ("a9611bf",)

SOURCE, DESTINATION = 8, 2056
Y, Z = -63, 24  # Feet are supported by the flat world's bedrock at -64.
ANCHOR_OFFSET = 12
BARREL = (SOURCE, Y, Z + 2)
ORE = (SOURCE, Y, Z - 2)
MINED = "remote_mined"


def _at(player, x):
    return f"if entity @a[name={player},gamemode=survival,x={x},y={Y},z={Z},dx=0,dy=0,dz=0]"


def _placement(players, actor_x):
    actor, source_anchor, destination_anchor = players
    return " ".join((_at(actor, actor_x), _at(source_anchor, SOURCE + ANCHOR_OFFSET),
                     _at(destination_anchor, DESTINATION + ANCHOR_OFFSET)))


def _return_to_source(s, players, yaw):
    actor, source_anchor, destination_anchor = players
    # Correct the actual position as well as the look angle for each survival action.
    s.cmd(f"tp {actor} {SOURCE + .5} {Y} {Z + .5} {yaw} 17")
    s.until(lambda: s.test(_placement(players, SOURCE)), "Players not at their source/anchor positions")
    s.wait_ticks(2)  # Allow the client's teleport acknowledgement to reach the server.
    if s.profile == "vanilla":
        return

    baseline = None

    def islands_ticking():
        nonlocal baseline
        clocks = s.clocks()
        if not all(name in clocks for name in players):
            return False
        source, destination = clocks[source_anchor], clocks[destination_anchor]
        handles = (source[0], destination[0])
        if handles[0] == handles[1] or clocks[actor][0] != handles[0]:
            return False
        if baseline is None or baseline[0] != handles:
            baseline = (handles, source[1], destination[1])
        return source[1] >= baseline[1] + 2 and destination[1] >= baseline[2] + 2

    s.until(islands_ticking, "The two player-anchored islands did not both advance")
    status = s.cmd("fabrolia regions playerticks")
    s.check("ON (" in status and f"eligibleOnline={CLIENTS}/{CLIENTS}" in status,
            f"Island player ticks not ready before the action: {status}")


def _warp_while(s, players, block_condition):
    actor = players[0]
    # Check the old state and teleport in the same command; no menu close or
    # block mutation is issued by the fixture during the transfer.
    reply = s.cmd(f"execute if block {block_condition} run tp {actor} {DESTINATION + .5} {Y} {Z + .5}")
    s.check(reply.startswith(f"Teleported {actor} to"), f"Warp lacked its old-block precondition: {block_condition}: {reply!r}")
    s.until(lambda: s.test(_placement(players, DESTINATION)), "Warp displaced an anchor or did not move the actor")


def _barrel_warps(s, players):
    actor = players[0]
    x, y, z = BARREL
    pos = f"{x} {y} {z}"
    closed = f"{pos} minecraft:barrel[open=false]"
    opened = f"{pos} minecraft:barrel[open=true]"
    s.cmd(f"setblock {pos} minecraft:barrel[facing=up]")
    s.cmd(f"item replace block {pos} container.0 with minecraft:emerald 11")
    s.cmd(f"item replace block {pos} container.26 with minecraft:gold_ingot 17")
    s.cmd(f"item replace entity {actor} hotbar.8 with minecraft:stick 5")
    s.check(s.test(f"if items block {pos} container.0 minecraft:emerald[count~11] "
                   f"if items block {pos} container.26 minecraft:gold_ingot[count~17] "
                   f"if items entity {actor} hotbar.8 minecraft:stick[count~5]"),
            "Barrel or player inventory was not seeded")
    contents = s.data(f"block {pos}", "Items")
    inventory = s.data(f"entity {actor}", "Inventory")

    for trial in range(1, s.rounds + 1):
        _return_to_source(s, players, yaw=0)
        s.check(s.test(f"if block {closed}"), "Barrel must start closed")
        s.packet(actor, "use_on", x=x, y=y, z=z, face=1)
        s.until(lambda: s.test(f"if block {opened}"), "Right-click did not actually open the barrel")
        _warp_while(s, players, opened)
        s.until(lambda: s.test(f"if block {closed}"), "Barrel did not close on the old island")
        s.check(s.test(_placement(players, DESTINATION)), "Players did not remain at their warp/anchor positions")
        s.observe(f"barrel-warp-{trial}", {
            "contents_unchanged": s.data(f"block {pos}", "Items") == contents,
            "inventory_unchanged": s.data(f"entity {actor}", "Inventory") == inventory,
            "dropped_items": s.count("type=minecraft:item"),
        }, {"contents_unchanged": True, "inventory_unchanged": True, "dropped_items": 0})


def _delayed_break_warps(s, players):
    actor = players[0]
    x, y, z = ORE
    pos = f"{x} {y} {z}"
    coal_ore = f"{pos} minecraft:coal_ore"
    nearby_drops = f"type=minecraft:item,x={x + .5},y={y + .5},z={z + .5},distance=..4"
    s.cmd(f"scoreboard objectives add {MINED} minecraft.mined:minecraft.coal_ore")

    for trial in range(1, s.rounds + 1):
        _return_to_source(s, players, yaw=180)
        s.cmd(f"item replace entity {actor} weapon.mainhand with minecraft:wooden_pickaxe")
        s.cmd(f"setblock {coal_ore}")
        s.check(s.test(f"if block {coal_ore}"), "Mine target was not placed")
        # A wooden pickaxe takes ~45 grounded ticks to mine coal ore. STOP well
        # before 70% progress requests vanilla's delayed completion, not an abort.
        s.packet(actor, "break", x=x, y=y, z=z, face=1, stage="start")
        s.wait_ticks(2)
        s.packet(actor, "break", x=x, y=y, z=z, face=1, stage="stop")
        s.wait_ticks(3)
        _warp_while(s, players, coal_ore)
        s.check(s.test(f"{_placement(players, DESTINATION)} if block {coal_ore}"),
                "Coal ore was already gone when the actor arrived at the destination")
        s.until(lambda: s.test(f"if block {pos} minecraft:air"),
                "The delayed break never completed at the old position after teleport")
        s.wait_ticks(2)
        s.check(s.test(_placement(players, DESTINATION)), "Delayed break displaced or disconnected a player")
        s.observe(f"delayed-break-after-warp-{trial}", {
            "mined_by_actor": s.score(actor, MINED),
            "dropped_items": s.count("type=minecraft:item"),
            "one_coal_at_source": s.test(f"if items entity @e[{nearby_drops}] contents minecraft:coal[count~1]"),
        }, {"mined_by_actor": trial, "dropped_items": 1, "one_coal_at_source": True})
        if trial < s.rounds:
            s.cmd(f"kill @e[{nearby_drops}]")


def run(s):
    players = s.names
    _, source_anchor, destination_anchor = players
    s.move(source_anchor, SOURCE + ANCHOR_OFFSET, z=Z, y=Y)
    s.move(destination_anchor, DESTINATION + ANCHOR_OFFSET, z=Z, y=Y)
    s.until(lambda: s.test(f"if loaded {SOURCE} {Y} {Z} if loaded {DESTINATION} {Y} {Z}"),
            "Player-anchored source and destination chunks did not load")
    _barrel_warps(s, players)
    _delayed_break_warps(s, players)
