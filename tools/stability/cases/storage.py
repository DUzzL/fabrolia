"""Exercise C2ME's first holder and disk POI load (205f89e, 22576e2).

Catch lost or duplicated entities, stale POI tickets, and stale async writes by
reopening dirty chunks and then restarting after back-to-back save generations.
"""

CLIENTS = 0
TERRAIN = "normal"
FIXES = ("205f89e", "22576e2")

Y = 311
CORNERS = ((-1, 4095), (0, 4095), (-1, 4096), (0, 4096))
FORCE = (-1, 4095, 0, 4096)
AREA = "x=-16,y=290,z=4080,dx=31,dy=29,dz=31"
CHEST = f"-2 {Y} 4097"
PILLAR = f"2 {Y} 4097"
JOB = f"0 {Y} 4095"
STORE = "fab_stability:storage"
OWNER_TAG = "fab_storage_keeper"
OWNER = f"@e[type=minecraft:villager,tag={OWNER_TAG},limit=1]"
OTHER_TAG = "fab_storage_contender"
OTHER = f"@e[type=minecraft:villager,tag={OTHER_TAG},limit=1]"
MEMORIES = "Brain.memories"
VILLAGER_DATA = 'VillagerData:{type:"minecraft:plains",profession:"minecraft:none",level:1}'


def _chunk_conditions(condition):
    return " ".join(f"{condition} loaded {x} {Y} {z}" for x, z in CORNERS)


def _inaccessible(s):
    # In 26.4 `unless loaded` also succeeds for a still-readable chunk that
    # has stopped entity ticking. /data distinguishes that from block access
    # being unavailable, without initiating a load of an inaccessible chunk.
    return all(
        s.cmd(f"data get block {x} {Y} {z}") == "That position is not loaded"
        for x, z in CORNERS
    )


def _remove_tickets(s):
    result = s.cmd("forceload remove " + " ".join(map(str, FORCE)))
    s.check(result.startswith("Unmarked 4 chunks in "), f"Removing fixture tickets: {result}")

    def unloaded():
        if not s.test(_chunk_conditions("unless")):
            return False
        if _inaccessible(s):
            return True
        # A block read in a still-accessible chunk can hold a short-lived
        # ticket. Leave actual game ticks between those reads.
        s.wait_ticks(4)
        return False

    s.until(unloaded, "all four fixture chunks became inaccessible after removing forceload")


def _job_claimed(s, selector):
    return s.test(
        f'if data entity {selector} {MEMORIES}."minecraft:job_site"'
        '.value{dimension:"minecraft:overworld",pos:[I;0,311,4095]}'
        f' if data entity {selector} VillagerData{{profession:"minecraft:fletcher"}}'
    )


def _manifest(epoch):
    return f'{{checkpoint:{{name:"storage-pad",epoch:{epoch}}},quadrant:[I;-1,256,{epoch}]}}'


def _shulker_contents(epoch):
    return (
        '[{slot:3,item:{id:"minecraft:emerald",'
        f'count:{7 + epoch},components:{{"minecraft:custom_data":{_manifest(epoch)}}}'
        '}},{slot:18,item:{id:"minecraft:gold_ingot",count:11}}]'
    )


def _pillar(epoch):
    return f"minecraft:quartz_pillar[axis={'xzy'[epoch - 1]}]"


def _write_checkpoint(s, epoch):
    s.cmd(f"setblock {PILLAR} {_pillar(epoch)}")
    s.cmd(
        f"item replace block {CHEST} container.7 with "
        f"minecraft:blue_shulker_box[minecraft:container={_shulker_contents(epoch)}]"
    )
    s.cmd(f"data modify storage {STORE} payload set value {_manifest(epoch)}")
    if epoch > 1:
        s.cmd(f"tag {OWNER} remove fab_storage_epoch_{epoch - 1}")
    s.cmd(f"tag {OWNER} add fab_storage_epoch_{epoch}")


def _inventory(s, epoch):
    # Inspect the actual slot and stack size, independent of the NBT encoding
    # of a unit count. The two inner slots and the custom payload must match.
    contents = s.data(f'block {CHEST}', 'Items')
    s.check(s.test(
        f'if items block {CHEST} container.7 minecraft:blue_shulker_box[count~1] '
        f'if data block {CHEST} Items[0].components{{"minecraft:container":{_shulker_contents(epoch)}}} '
        f'unless data block {CHEST} Items[1] '
        f'unless data block {CHEST} Items[0].components."minecraft:container"[2]'
    ), f'Checkpoint {epoch} inventory mismatch: {contents}')
    return True


def _record_checkpoint(s, label, uuid, epoch):
    s.check(s.test(_chunk_conditions("if")), f"{label}: not all chunks and their entities are ready")
    floor = " ".join(f"if block {x} {Y - 1} {z} minecraft:smooth_stone" for x, z in CORNERS)
    s.observe(label, {
        "same_uuid": s.data(f"entity {OWNER}", "UUID") == uuid,
        "uuid_copies": s.count(f"nbt={{UUID:{uuid}}}"),
        "keeper_tags": s.count(f"tag={OWNER_TAG}"),
        "villagers": s.count(f"type=minecraft:villager,{AREA}"),
        "drops": s.count(f"type=minecraft:item,{AREA}"),
        "keeper_epoch": s.test(
            f"if entity @e[type=minecraft:villager,tag={OWNER_TAG},tag=fab_storage_epoch_{epoch},nbt={{NoAI:1b}}] "
            f"unless data entity {OWNER} Tags[2]"
        ),
        "job_site": _job_claimed(s, OWNER),
        "inventory": _inventory(s, epoch),
        "command_storage": s.test(f"if data storage {STORE} payload{_manifest(epoch)}"),
        "blocks": s.test(
            f"{floor} if block {CHEST} minecraft:chest[facing=south,type=single,waterlogged=false] "
            f"if block {JOB} minecraft:fletching_table if block {PILLAR} {_pillar(epoch)}"
        ),
    }, {
        "same_uuid": True, "uuid_copies": 1, "keeper_tags": 1, "villagers": 1,
        "drops": 0, "keeper_epoch": True, "job_site": True, "inventory": True,
        "command_storage": True, "blocks": True,
    })


def _prove_poi_reservation(s):
    # An adult's positive Age counts down on its own ticks. This gives the
    # contender a full acquisition window even if island time and Main diverge.
    age = 6000
    s.cmd(f'summon minecraft:villager 1.5 {Y} 4095.5 '
          f'{{Age:{age},Tags:["{OTHER_TAG}"],{VILLAGER_DATA}}}')
    unclaimed = (
        f'unless data entity {OTHER} {MEMORIES}."minecraft:potential_job_site" '
        f'unless data entity {OTHER} {MEMORIES}."minecraft:job_site"'
    )

    def had_a_chance():
        s.check(s.test(unclaimed), "Contender claimed the keeper's occupied workstation")
        return int(s.data(f"entity {OTHER}", "Age")) <= age - 80

    s.until(had_a_chance, "live contender ticked through an acquisition window without a POI")
    # A positive reachability control at the very same POI, after a real
    # release. Check the contender still has no claim in the release command.
    result = s.cmd(f"execute {unclaimed} run kill {OWNER}")
    s.check(result.startswith("Killed "), f"Could not release the keeper's workstation: {result}")
    s.until(lambda: _job_claimed(s, OTHER), "contender acquired the same workstation after release")
    s.observe("storage-poi-release", {
        "keepers": s.count(f"tag={OWNER_TAG}"),
        "villagers": s.count(f"type=minecraft:villager,{AREA}"),
        "drops": s.count(f"type=minecraft:item,{AREA}"),
    }, {"keepers": 0, "villagers": 1, "drops": 0})


def run(s):
    s.observe("storage-remote-cold", _inaccessible(s), True)
    s.force(*FORCE)
    # Read only: normal generation supplies the bottom bedrock in each of the
    # four columns. The actual fixture straddles x=-1/0 and z=4095/4096 at y=311.
    bedrock = " ".join(f"if block {x} -64 {z} minecraft:bedrock" for x, z in CORNERS)
    s.observe("storage-first-generated-chunks", s.test(f'{_chunk_conditions("if")} {bedrock}'), True)
    s.cmd("time set 2000")
    s.cmd("weather clear 1d")
    s.fill("minecraft:smooth_stone", -5, Y - 1, 4092, 4, Y - 1, 4099)
    s.fill("minecraft:glass", -5, Y, 4092, 4, Y + 1, 4099)
    s.fill("minecraft:air", -4, Y, 4093, 3, Y + 1, 4098)
    s.cmd(f"setblock {CHEST} minecraft:chest[facing=south]")
    s.cmd(f"setblock {JOB} minecraft:fletching_table")
    s.cmd(f'summon minecraft:villager -1.5 {Y} 4095.5 {{Tags:["{OWNER_TAG}"],{VILLAGER_DATA}}}')
    s.until(lambda: _job_claimed(s, OWNER), "first villager claimed the cross-boundary workstation")
    # Keep the claim as acquired by gameplay, but prevent the owner from
    # silently repairing a lost Brain memory or re-taking a vacant ticket.
    s.cmd(f"data merge entity {OWNER} {{NoAI:1b}}")
    uuid = s.data(f"entity {OWNER}", "UUID")
    _write_checkpoint(s, 1)
    _record_checkpoint(s, "storage-before-unload", uuid, 1)

    _remove_tickets(s)
    s.observe("storage-unloaded-villager-invisible", s.count(f"tag={OWNER_TAG}"), 0)
    s.force(*FORCE)
    _record_checkpoint(s, "storage-dirty-reopen", uuid, 1)

    _write_checkpoint(s, 2)
    s.check(_inventory(s, 2), "Older async save checkpoint was not installed")
    result = s.cmd("save-all")
    s.check("Saved the game" in result, f"Ordinary save did not complete: {result}")
    _write_checkpoint(s, 3)
    s.save()
    s.restart()

    # Do not re-add the tickets: their survival is an independent persisted
    # state check and proves that the reopened region loads on its own.
    s.observe("storage-restored-tickets", sum(
        s.cmd(f"forceload query {x} {z}").endswith(" is marked for force loading")
        for x, z in CORNERS
    ), 4)
    s.until(lambda: s.test(_chunk_conditions("if")), "persisted force tickets restored all chunk entities")
    _record_checkpoint(s, "storage-restart-latest-checkpoint", uuid, 3)
    _prove_poi_reservation(s)
