"""Visits shorter than the load of the chunks between two players: a chunk that comes too late must not join the islands."""

import re

from cases.players import WEST, Y, Z

CLIENTS = 3
MIDDLE, EAST = 360, 712
STAYS = (3, 5, 8, 3, 5, 8)


def _cells(s):
    return sorted(int(n) for n in re.findall(r' cells=(\d+)\+', s.cmd('fabrolia regions top verbose 10')))


def run(s):
    west, east, visitor = s.names
    for name, x, z in ((west, WEST, Z), (east, EAST, Z), (visitor, WEST, Z + 4)):
        s.move(name, x, z, Y)
    s.wait_ticks(120)
    apart = [] if s.profile == 'vanilla' else _cells(s)
    for i, stay in enumerate(STAYS):
        s.move(visitor, MIDDLE, Z + 4, Y)
        s.wait_ticks(stay)
        s.move(visitor, WEST, Z + 4, Y)
        s.wait_ticks(230)
        if apart:
            s.check(_cells(s) == apart, f'visit {i} of {stay} ticks: {apart} cells per island before, {_cells(s)} after')
    s.observe('visitor-home', s.test(f'if entity @a[name={visitor},x={WEST},y={Y},z={Z + 4},distance=..4]'), True)
