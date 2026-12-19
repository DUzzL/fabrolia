"""Two returning players must both receive the sign's text in the full chunk, not just an incremental update."""

CLIENTS = 2


def run(s):
    # Install the block entity while neither client can receive a block update.
    s.force(8, 24, 8, 24)
    s.disconnect()
    marker = 'fabrolia_chunk_sign'
    s.cmd('setblock 8 -63 24 oak_sign{front_text:{messages:["' + marker + '","","",""]}}')
    s.check(marker in s.data('block 8 -63 24', 'front_text.messages'), 'Missing text on server sign')
    s.connect(chunk_marker=marker)
    for player in s.names:
        receipt = f'CHUNK {player} 0 1\n'
        s.until(lambda: receipt in s.wire_log.read_text(), f'{player} did not receive the sign in chunk 0,1')
    s.observe('recipients', sorted(line.split()[1] for line in s.wire_log.read_text().splitlines()
                                   if line.startswith('CHUNK ')), s.names)
