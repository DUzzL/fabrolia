"""Resume a cross-chunk piston and two scheduled redstone ticks after a cold restart."""

CLIENTS = 0

# Straddle X=2048, well away from any startup chunks. The piston pushes east
# across the chunk edge, and the dropper inserts into a barrel across it.
_PISTON_POWER = "2045 80 21"
_PISTON = "2046 80 21"
_HEAD = "2047 80 21"
_LANDING = "2048 80 21"
_BEYOND = "2049 80 21"
_DROP_POWER = "2046 80 25"
_DROPPER = "2047 80 25"
_BARREL = "2048 80 25"
_LAMP = "2048 80 29"
_LAMP_POWER = "2049 80 29"
_ITEM = "minecraft:amethyst_shard"
_PAYLOAD = "quartz_pillar[axis=z]"
_MOVING = "moving_piston[facing=east]"
_BASE_EXTENDED = "sticky_piston[facing=east,extended=true]"
_EXTENDED = (
    (_PISTON, _BASE_EXTENDED),
    (_HEAD, "piston_head[facing=east,type=sticky]"),
    (_LANDING, _PAYLOAD),
    (_BEYOND, "air"),
)


def _put(s, position, state):
    s.cmd(f"setblock {position} minecraft:{state}")


def _blocks(s, label, *blocks):
    s.observe(label, s.test(" ".join(f"if block {pos} minecraft:{state}" for pos, state in blocks)), True)


def _stock(s, label, source, destination):
    stock = {
        name: s.test(f"if items block {pos} container.0 {_ITEM}[count~{amount}] "
                     f"unless data block {pos} Items[1]")
        for name, pos, amount in (("dropper", _DROPPER, source), ("barrel", _BARREL, destination))
    }
    stock["loose_items"] = s.count("type=minecraft:item")
    s.observe(label, stock, {"dropper": True, "barrel": True, "loose_items": 0})


def _checkpoint(s, label):
    _blocks(s, label + "-piston-in-flight",
            (_PISTON_POWER, "redstone_block"), (_PISTON, _BASE_EXTENDED),
            (_HEAD, _MOVING + '{blockState:{id:"minecraft:piston_head"},extending:1b,progress:0.5f}'),
            (_LANDING, _MOVING + '{blockState:{id:"minecraft:quartz_pillar",properties:{axis:"z"}},'
                                 'extending:1b,progress:0.5f}'),
            (_BEYOND, "air"))
    _blocks(s, label + "-signals-pending-with-inputs-off",
            (_DROP_POWER, "air"), (_DROPPER, "dropper[facing=east,triggered=false]"),
            (_LAMP_POWER, "air"), (_LAMP, "redstone_lamp[lit=true]"))
    _stock(s, label + "-stock-before-transfer", 5, 2)


def run(s):
    area = (2045, 21, 2049, 29)
    bounds = s.force(*area)
    s.cmd("tick freeze")
    _put(s, _PISTON, "sticky_piston[facing=east]")
    _put(s, _HEAD, _PAYLOAD)
    _put(s, _BARREL, "barrel")
    _put(s, _DROPPER, "dropper[facing=east]")
    _put(s, _LAMP, "redstone_lamp")
    s.cmd(f"item replace block {_DROPPER} container.0 with {_ITEM} 5")
    s.cmd(f"item replace block {_BARREL} container.0 with {_ITEM} 2")

    for power in (_PISTON_POWER, _DROP_POWER, _LAMP_POWER):
        _put(s, power, "redstone_block")
    s.step(2)
    _blocks(s, "restart-dropper-armed-and-lamp-powered",
            (_DROPPER, "dropper[triggered=true]"), (_LAMP, "redstone_lamp[lit=true]"))
    # The dropper's four-tick delay has two ticks left. Removing its input
    # rules out a new rising edge at boot; removing the lamp's input now
    # queues a second deadline, four ticks from the checkpoint.
    _put(s, _DROP_POWER, "air")
    _put(s, _LAMP_POWER, "air")
    _checkpoint(s, "restart-before-save")
    s.save()

    # The harness needs active ticks to finish boot. Remove only the fixture's
    # tickets while frozen so its chunks cannot advance during startup, then
    # reload the saved work under a fresh freeze.
    reply = s.cmd(f"forceload remove {bounds}")
    s.check(reply.startswith("Unmarked 2 chunks in "), f"Removing circuit tickets: {reply}")
    s.restart()
    s.observe("restart-circuit-cold-after-boot", s.test(f"unless loaded {_PISTON} unless loaded {_BARREL}"), True)
    s.cmd("tick freeze")
    try:
        s.force(*area)
        _checkpoint(s, "restart-reopened")
        s.step()
        _blocks(s, "restart-motion-continues-on-first-tick", (_HEAD, _MOVING), (_LANDING, _MOVING))
        _stock(s, "restart-dropper-not-due-on-first-tick", 5, 2)
        s.step()
        _blocks(s, "restart-piston-materializes-on-second-tick", *_EXTENDED)
        _stock(s, "restart-dropper-delivers-on-second-tick", 4, 3)
        s.step()
        _blocks(s, "restart-lamp-not-due-on-third-tick", (_LAMP, "redstone_lamp[lit=true]"))
        s.step()
        _blocks(s, "restart-lamp-unpowers-on-fourth-tick", (_LAMP, "redstone_lamp[lit=false]"))
        s.step(12)
        _blocks(s, "restart-circuit-stays-settled", *_EXTENDED,
                (_LAMP, "redstone_lamp[lit=false]"), (_DROPPER, "dropper[triggered=false]"))
        _stock(s, "restart-dropper-does-not-replay", 4, 3)

        # The restored piston still pulls a real block, and an intentional
        # new dropper edge causes exactly one additional handoff.
        _put(s, _PISTON_POWER, "air")
        _put(s, _DROP_POWER, "redstone_block")
        s.step(2)
        _put(s, _DROP_POWER, "air")
        s.step(2)
        _blocks(s, "restart-piston-retracts-restored-payload",
                (_PISTON, "sticky_piston[facing=east,extended=false]"),
                (_HEAD, _PAYLOAD), (_LANDING, "air"), (_BEYOND, "air"))
        _stock(s, "restart-dropper-still-accepts-new-pulse", 3, 4)
    finally:
        s.cmd("tick unfreeze")
