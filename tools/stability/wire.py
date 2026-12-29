#!/usr/bin/env python3
"""Headless Minecraft Java 26.4 players for a disposable loopback world.

Run with PORT COUNT. After READY COUNT, send newline-delimited JSON objects
with id (positive integer), name (Wire001, Wire002, ...), action, and its fields:
command(command), respawn(command=None), use(yaw=None, pitch=None),
use_on(x, y, z, face=1), break(x, y, z, stage, face=1), input(shift),
move(), walk(x, z, yaw, steps, speed=0.2), quit_after_use(yaw=None, pitch=None, delay_ms=220),
leave(), expect_kick() or join().
walk takes one move() step per client tick once the server has placed the player
near x, z, and stops at the next server teleport or respawn. After leave or
expect_kick the connection may close; join logs the same player in again.
The End credits are answered with a respawn request, like a player closing them.
Angles default to the last synchronized view; block faces are
down/up/north/south/west/east (0 through 5). Both uses are main-hand.
Commands are unsigned and have no leading slash.

SENT id confirms the socket write, not the action's in-game result.
Plain quit or EOF closes all connections; quit_after_use does so after
the specified shot delay.
"""

import argparse
import asyncio
import hashlib
import json
import math
import os
import struct
import sys
import threading
import uuid


# From the 26.4 server jar's version.json and javap of LoginProtocols,
# ConfigurationProtocols and GameProtocols (including the play bundle delimiter).
PROTOCOL = 778
LOOPBACK = '127.0.0.1'
JOIN_TIMEOUT = 60
CLIENT_TICK = 0.05

SB = {
    'login': dict(HELLO=0, QUERY_ANSWER=2, ACKNOWLEDGE=3, COOKIE=4, OPTIONS_APPLIED=5),
    'configuration': dict(INFORMATION=0, COOKIE=1, CUSTOM_PAYLOAD=2, FINISH=3,
                          KEEP_ALIVE=4, PONG=5, RESOURCE_PACK=6, KNOWN_PACKS=7,
                          ACCEPT_CODE_OF_CONDUCT=9),
    'play': dict(TELEPORT_ACK=0, COMMAND=7, CHUNK_ACK=11, RESPAWN=12, TICK_END=13, CONFIGURE=16,
                 COOKIE=21, KEEP_ALIVE=28, POS=30, ACTION=41, INPUT=43, LOADED=44, PONG=45,
                 RESOURCE_PACK=50, USE_ON=66, USE=67),
}


def varint(value):
    encoded = bytearray()
    while value >= 128:
        encoded.append((value & 127) | 128)
        value >>= 7
    encoded.append(value)
    return bytes(encoded)


def varint_end(data, pos, end):
    for i in range(pos, min(pos + 5, end)):
        if data[i] < 128:
            return i + 1
    raise ValueError('truncated or oversized VarInt')


def utf(s):
    data = s.encode('utf-8')
    return varint(len(data)) + data


def frame(packet_id, body=b''):
    # All serverbound IDs here are one byte; most frames fit a one-byte length too.
    size = 1 + len(body)
    if size < 128:
        return bytes((size, packet_id)) + body
    return varint(size) + bytes((packet_id,)) + body


CONFIG_HELLO = (
    frame(SB['configuration']['CUSTOM_PAYLOAD'], utf('minecraft:brand') + utf('vanilla'))
    + frame(SB['configuration']['CUSTOM_PAYLOAD'], utf('minecraft:mod_list') + b'\x00')
    # View distance 10; the server's view-distance still caps chunk delivery.
    + frame(SB['configuration']['INFORMATION'], utf('en_us') + b'\x0a\x00\x01\x7f\x01\x00\x01\x00')
)
PLAY = SB['play']
TICK_END = frame(PLAY['TICK_END'])
CHUNK_ACK = frame(PLAY['CHUNK_ACK'], struct.pack('>f', 8.0))
PLAYER_LOADED = frame(PLAY['LOADED'])
RESPAWN_REQUEST = frame(PLAY['RESPAWN'], b'\x00')  # PERFORM_RESPAWN
MAIN_HAND = b'\x00'
TELEPORT = struct.Struct('>ddddddffI')
POSE = struct.Struct('>dddff')
LOOK = struct.Struct('>f?f?')
FLOAT = struct.Struct('>f')
ANGLES = struct.Struct('>ff')
# BlockHitResult coordinates are relative to the block; neither inside nor on the border.
FACE_HITS = tuple(struct.pack('>fff??', x, y, z, False, False) for x, y, z in (
    (0.5, 0.0, 0.5), (0.5, 1.0, 0.5), (0.5, 0.5, 0.0),
    (0.5, 0.5, 1.0), (0.0, 0.5, 0.5), (1.0, 0.5, 0.5),
))
# CHANGE_DESTROY_DIRECTION occupies ordinal 1 in protocol 778.
BREAK_STAGES = {'start': 0, 'abort': 2, 'stop': 3}


def f32(value):
    return FLOAT.unpack(FLOAT.pack(value))[0]


def offline_id(name):
    digest = hashlib.md5(f'OfflinePlayer:{name}'.encode(), usedforsecurity=False).digest()
    return uuid.UUID(bytes=digest, version=3)


def block_target(x, y, z, face):
    if type(face) is not int or not 0 <= face < len(FACE_HITS):
        raise ValueError('face must be a direction ID from 0 to 5')
    if not (type(x) is type(y) is type(z) is int
            and -(1 << 25) <= x < (1 << 25) and -(1 << 25) <= z < (1 << 25)
            and -(1 << 11) <= y < (1 << 11)):
        raise ValueError('expected integer coordinates that fit a BlockPos')
    packed = (x & 0x3ffffff) << 38 | (z & 0x3ffffff) << 12 | (y & 0xfff)
    return struct.pack('>QB', packed, face)


def command_frame(command):
    if not isinstance(command, str) or not command or command.startswith('/'):
        raise ValueError('command must be a nonempty string without a leading slash')
    return frame(PLAY['COMMAND'], utf(command))


def respawn_frames(command=None):
    return RESPAWN_REQUEST if command is None else command_frame(command) + RESPAWN_REQUEST


def input_frame(shift):
    if type(shift) is not bool:
        raise ValueError('shift must be a boolean')
    return frame(PLAY['INPUT'], b'\x20' if shift else b'\x00')


class WireClient(asyncio.Protocol):
    def __init__(self, session, number):
        self.session = session
        self.name = f'Wire{number:03d}'
        self.transport = None
        self.accepted = asyncio.Event()
        self.closed = asyncio.Event()
        self.pending_sent = []
        self.set_state('login')
        self.tail = b''
        self.skip = 0
        self.play_login = False
        self.loaded = False
        self.pose = (0.0, 0.0, 0.0, -180.0, 0.0)
        self.sequence = 0
        self.route = None
        self.walking = False
        self.leaving = False

    def set_state(self, state):
        self.state = state
        self.handlers = CB[state]

    async def connect(self):
        try:
            async with asyncio.timeout(JOIN_TIMEOUT):
                await self.session.loop.create_connection(lambda: self, LOOPBACK, self.session.port)
                await self.accepted.wait()
        except TimeoutError:
            self.fail(f'not accepted into play within {JOIN_TIMEOUT}s')
        except OSError as exc:
            self.fail(str(exc))

    def connection_made(self, transport):
        self.transport = transport
        if self.session.done.done():
            transport.close()
            return
        # Resume only once the entire write buffer has reached the socket.
        transport.set_write_buffer_limits(high=0)
        handshake = frame(0, varint(PROTOCOL) + utf('localhost')
                          + struct.pack('>HB', self.session.port, 2))
        try:
            self.write(handshake + frame(SB['login']['HELLO'], utf(self.name) + offline_id(self.name).bytes))
        except OSError as exc:
            self.fail(str(exc))

    def connection_lost(self, exc):
        self.transport = None
        self.loaded = False
        self.closed.set()
        self.fail(str(exc) if exc is not None else 'server closed the connection')

    def resume_writing(self):
        for request_id, delay in self.pending_sent:
            if delay is not None:
                self.session.loop.call_later(delay, self.session.finish)
            print(f'SENT {request_id}', flush=True)
        self.pending_sent.clear()

    def fail(self, reason):
        if not self.leaving:
            self.session.finish(f'{self.name} [{self.state}]: {reason}')

    def write(self, data):
        transport = self.transport
        if transport is None or transport.is_closing():
            raise ConnectionError(f'{self.name}: connection is closing')
        transport.write(data)
        if transport.is_closing():
            raise ConnectionError(f'{self.name}: socket write failed')

    def send(self, name, body=b''):
        self.write(frame(SB[self.state][name], body))

    def data_received(self, data):
        if self.session.done.done() or self.leaving and (self.transport is None or self.transport.is_closing()):
            return
        try:
            self.receive(data)
        except (OSError, ValueError, struct.error) as exc:
            self.fail(str(exc))

    def receive(self, data):
        # Skip uninterpreted frames in place, even if a large chunk crosses TCP reads.
        pos = self.skip
        if pos >= len(data):
            self.skip -= len(data)
            return
        self.skip = 0
        if self.tail:
            data = self.tail + data
            self.tail = b''
        size = len(data)
        while pos < size:
            length = data[pos]
            p = pos + 1
            if length & 128:
                if p == size:
                    break
                b = data[p]
                p += 1
                length = (length & 127) | ((b & 127) << 7)
                if b & 128:
                    if p == size:
                        break
                    b = data[p]
                    p += 1
                    if b & 128:
                        raise ValueError('frame length wider than 21 bits')
                    length |= b << 14
            if length == 0:
                raise ValueError('empty frame')
            end = p + length
            if p == size:
                break
            packet_id = data[p]
            p += 1
            if packet_id & 128:
                if p == end:
                    raise ValueError('truncated packet ID')
                if p == size:
                    break
                b = data[p]
                p += 1
                if b & 128:
                    raise ValueError('packet ID wider than 26.4 registration table')
                packet_id = (packet_id & 127) | (b << 7)
            handler = self.handlers.get(packet_id)
            if handler is not None:
                if end > size:
                    break
                handler(self, data, p, end)
            elif self.state == 'login':
                raise ValueError(f'unknown login packet {packet_id}')
            elif end > size:
                self.skip = end - size
                return
            pos = end
        if pos < size:
            self.tail = data[pos:]

    def leave(self):
        self.leaving = True
        self.loaded = False
        if self.transport is not None:
            self.transport.close()

    def disconnect(self, data, pos, end):
        if self.leaving:
            self.leave()
            return
        if self.state == 'login':  # Login uses UTF-8 JSON, later phases use network NBT.
            pos = varint_end(data, pos, end)
        reason = data[pos:min(end, pos + 240)].decode('utf-8', 'replace')
        raise ValueError(f'server disconnect: {reason!r}')

    def encryption(self, data, pos, end):
        raise ValueError('server requested encryption; requires online-mode=false')

    def compression(self, data, pos, end):
        raise ValueError('server requested compression; requires network-compression-threshold=-1')

    def transfer(self, data, pos, end):
        raise ValueError('server transfer refused; loopback lab only')

    def login_finished(self, data, pos, end):
        # The 26.4 GameProfile + session UUID is followed by connection option flags.
        if end == pos or data[end - 1] != 0:
            raise ValueError('login requires unsupported connection options')
        self.send('ACKNOWLEDGE')
        self.set_state('configuration')
        self.write(CONFIG_HELLO)

    def apply_options(self, data, pos, end):
        if end - pos != 1 or data[pos] != 0:
            raise ValueError('server requested connection options; requires offline, uncompressed login')
        self.send('OPTIONS_APPLIED')

    def login_query(self, data, pos, end):
        self.send('QUERY_ANSWER', data[pos:varint_end(data, pos, end)] + b'\x00')

    def cookie(self, data, pos, end):
        self.send('COOKIE', data[pos:end] + b'\x00')  # No stored cookies or sessions.

    def keep_alive(self, data, pos, end):
        self.send('KEEP_ALIVE', data[pos:end])

    def ping(self, data, pos, end):
        self.send('PONG', data[pos:end])

    def resource_pack(self, data, pos, end):
        self.send('RESOURCE_PACK', data[pos:pos + 16] + b'\x01')  # UUID + DECLINED; never fetch URLs.

    def known_packs(self, data, pos, end):
        self.send('KNOWN_PACKS', b'\x00')  # Headless; no cached registries to advertise.

    def code_of_conduct(self, data, pos, end):
        self.send('ACCEPT_CODE_OF_CONDUCT')

    def finish_configuration(self, data, pos, end):
        self.send('FINISH')
        self.set_state('play')

    def start_configuration(self, data, pos, end):
        self.loaded = False
        self.play_login = False
        self.send('CONFIGURE')
        self.set_state('configuration')

    def join_play(self, data, pos, end):
        self.play_login = True

    def respawned(self, data, pos, end):
        # Both death and inter-dimension travel start a fresh client load cycle.
        self.loaded = False
        if self.walking:
            self.route = None
            self.walking = False
        if not data[end - 1] & 2:  # KEEP_ENTITY_DATA keeps the old rotation.
            self.pose = (*self.pose[:3], -180.0, 0.0)

    def teleport(self, data, pos, end):
        body = varint_end(data, pos, end)
        if not self.play_login or end - body != TELEPORT.size:
            raise ValueError('invalid play teleport')
        x, y, z, _, _, _, yaw, pitch, relatives = TELEPORT.unpack_from(data, body)
        ox, oy, oz, oyaw, opitch = self.pose
        x += ox if relatives & 1 else 0.0
        y += oy if relatives & 2 else 0.0
        z += oz if relatives & 4 else 0.0
        yaw = f32(yaw + (oyaw if relatives & 8 else 0.0))
        pitch = max(-90.0, min(90.0, f32(pitch + (opitch if relatives & 16 else 0.0))))
        self.pose = (x, y, z, yaw, pitch)
        if self.walking:
            self.route = None
            self.walking = False
        # 26.4 ACK contains the teleport ID and absolute pose, not a second move packet.
        ack = frame(PLAY['TELEPORT_ACK'], data[pos:body] + POSE.pack(*self.pose))
        if self.loaded:
            self.write(ack)
        else:
            self.write(ack + PLAYER_LOADED)
            self.loaded = True
            self.accepted.set()

    def rotation(self, data, pos, end):
        if end - pos != LOOK.size:
            raise ValueError('invalid play rotation')
        yaw, relative_y, pitch, relative_x = LOOK.unpack_from(data, pos)
        x, y, z, oyaw, opitch = self.pose
        yaw = f32(yaw + (oyaw if relative_y else 0.0))
        pitch = max(-90.0, min(90.0, f32(pitch + (opitch if relative_x else 0.0))))
        self.pose = (x, y, z, yaw, pitch)

    def chunk_batch_finished(self, data, pos, end):
        self.write(CHUNK_ACK)

    def game_event(self, data, pos, end):
        if data[pos] == 4:  # WIN_GAME: the player is out of the world until the client asks to respawn.
            self.write(RESPAWN_REQUEST)

    def client_tick(self):
        if self.route is None:
            return TICK_END
        x, z, yaw, steps, speed = self.route
        if not self.walking:
            if abs(self.pose[0] - x) > 0.7 or abs(self.pose[2] - z) > 0.7:
                return TICK_END
            self.walking = True
            self.pose = (*self.pose[:3], f32(yaw), 0.0)
        if steps > 1:
            self.route = (x, z, yaw, steps - 1, speed)
        else:
            self.route = None
            self.walking = False
        return self.move(speed)

    def next_sequence(self):
        self.sequence += 1
        return varint(self.sequence)

    def use(self, yaw=None, pitch=None):
        x, y, z, current_yaw, current_pitch = self.pose
        yaw = current_yaw if yaw is None else yaw
        pitch = current_pitch if pitch is None else pitch
        if not math.isfinite(yaw) or not math.isfinite(pitch):
            raise ValueError('use angles must be finite')
        angles = ANGLES.pack(yaw, pitch)
        self.pose = (x, y, z, *ANGLES.unpack(angles))
        return frame(PLAY['USE'], MAIN_HAND + self.next_sequence() + angles)

    def use_on(self, x, y, z, face=1):
        hit = block_target(x, y, z, face) + FACE_HITS[face]
        return frame(PLAY['USE_ON'], MAIN_HAND + hit + self.next_sequence())

    def break_block(self, x, y, z, stage, face=1):
        target = block_target(x, y, z, face)
        step = BREAK_STAGES[stage]
        sequence = b'\x00' if stage == 'abort' else self.next_sequence()
        return frame(PLAY['ACTION'], bytes((step,)) + target + sequence)

    def move(self, speed=0.2):
        if not self.loaded:
            raise ValueError('move requires a loaded player position')
        x, y, z, yaw, pitch = self.pose
        heading = math.radians(yaw)
        x -= speed * math.sin(heading)
        z += speed * math.cos(heading)
        self.pose = (x, y, z, yaw, pitch)
        # One position per client tick; close the tick without a periodic position reminder.
        return frame(PLAY['POS'], struct.pack('>dddB', x, y, z, 1)) + TICK_END

    def act(self, request_id, action, fields):
        if self.state != 'play' or not self.play_login:
            raise ValueError(f'{self.name} is not in play')
        delay = None
        match action:
            case 'command':
                data = command_frame(**fields)
            case 'respawn':
                # Keep an optional command immediately before respawn in one write.
                data = respawn_frames(**fields)
            case 'use':
                data = self.use(**fields)
            case 'quit_after_use':
                delay_ms = fields.pop('delay_ms', 220)
                if not math.isfinite(delay_ms) or delay_ms < 0:
                    raise ValueError('delay_ms must be finite and nonnegative')
                delay = delay_ms / 1000
                data = self.use(**fields)
            case 'use_on':
                data = self.use_on(**fields)
            case 'break':
                data = self.break_block(**fields)
            case 'input':
                data = input_frame(**fields)
            case 'move':
                data = self.move(**fields)
            case 'walk':
                self.route = (fields['x'], fields['z'], fields['yaw'], fields['steps'], fields.get('speed', 0.2))
                self.walking = False
                data = b''
            case _:
                raise ValueError(f'unknown action {action!r}')
        self.write(data)
        self.pending_sent.append((request_id, delay))
        if not self.transport.get_write_buffer_size():
            self.resume_writing()


CB = {
    'login': {0: WireClient.disconnect, 1: WireClient.encryption, 2: WireClient.login_finished,
              3: WireClient.compression, 4: WireClient.login_query, 5: WireClient.cookie,
              6: WireClient.apply_options},
    'configuration': {0: WireClient.cookie, 2: WireClient.disconnect,
                      3: WireClient.finish_configuration, 4: WireClient.keep_alive,
                      5: WireClient.ping, 9: WireClient.resource_pack, 12: WireClient.transfer,
                      15: WireClient.known_packs, 20: WireClient.code_of_conduct},
    'play': {12: WireClient.chunk_batch_finished, 22: WireClient.cookie, 33: WireClient.disconnect,
             40: WireClient.game_event, 46: WireClient.keep_alive, 51: WireClient.join_play, 63: WireClient.ping,
             74: WireClient.teleport, 75: WireClient.rotation, 83: WireClient.resource_pack,
             85: WireClient.respawned, 121: WireClient.start_configuration, 133: WireClient.transfer},
}


class Session:
    def __init__(self, port, count):
        self.loop = asyncio.get_running_loop()
        self.port = port
        self.done = self.loop.create_future()
        self.stdin = b''
        self.clients = {}
        self.joining = set()
        for number in range(1, count + 1):
            client = WireClient(self, number)
            self.clients[client.name] = client

    def finish(self, problem=None):
        if not self.done.done():
            self.done.set_result(problem)

    def read_stdin(self):
        # Raw reads work even where the event loop cannot watch stdin, and
        # don't hold a buffered I/O lock if a timed quit ends the process.
        while True:
            try:
                data = os.read(0, 4096)
            except OSError as exc:
                data = exc
            try:
                self.loop.call_soon_threadsafe(self.feed_stdin, data)
            except RuntimeError:
                if not self.loop.is_closed():
                    raise
                return
            if not data or isinstance(data, OSError):
                return

    def feed_stdin(self, data):
        if self.done.done():
            return
        if isinstance(data, OSError):
            self.finish(f'stdin: {data}')
            return
        if not data:
            self.finish()
            return
        lines = (self.stdin + data).split(b'\n')
        self.stdin = lines.pop()
        for line in lines:
            line = line.strip()
            if not line:
                continue
            if line == b'quit':
                self.finish()
                return
            try:
                request = json.loads(line)
                if not isinstance(request, dict):
                    raise ValueError('expected a JSON object')
                request_id = request.pop('id')
                if type(request_id) is not int or request_id < 1:
                    raise ValueError('id must be a positive integer')
                client = self.clients[request.pop('name')]
                action = request.pop('action')
                if action == 'join':
                    task = self.loop.create_task(self.rejoin(client, request_id))
                    self.joining.add(task)
                    task.add_done_callback(self.joining.discard)
                elif action in ('leave', 'expect_kick'):
                    client.leaving = True
                    if action == 'leave':
                        client.leave()
                    print(f'SENT {request_id}', flush=True)
                else:
                    client.act(request_id, action, request)
            except (KeyError, TypeError, ValueError, OverflowError, OSError, struct.error) as exc:
                self.finish(f'stdin request {line!r}: {exc}')
                return

    async def rejoin(self, old, request_id):
        old.leave()
        client = self.clients[old.name] = WireClient(self, int(old.name[4:]))
        await client.connect()
        print(f'SENT {request_id}', flush=True)

    async def join(self):
        # Preserve admission order so the first player has later live roster entries.
        for client in self.clients.values():
            await client.connect()
            if self.done.done():
                return
        print(f'READY {len(self.clients)}', flush=True)

    async def tick(self):
        while not self.done.done():
            await asyncio.sleep(CLIENT_TICK)
            for client in self.clients.values():
                if client.loaded and not client.leaving:
                    try:
                        client.write(client.client_tick())
                    except OSError as exc:
                        client.fail(str(exc))
                        return

    async def run(self):
        threading.Thread(target=self.read_stdin, name='wire-stdin', daemon=True).start()
        try:
            async with asyncio.TaskGroup() as tasks:
                join = tasks.create_task(self.join())
                tick = tasks.create_task(self.tick())
                try:
                    return await self.done
                finally:
                    join.cancel()
                    tick.cancel()
        finally:
            closing = [client for client in self.clients.values() if client.transport is not None]
            for client in closing:
                client.transport.close()
            for client in closing:
                await client.closed.wait()


async def run(port, count):
    return await Session(port, count).run()


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument('port', type=int)
    parser.add_argument('count', type=int)
    args = parser.parse_args()
    if not 1 <= args.port <= 65535 or args.count < 1:
        parser.error('port must be 1..65535 and count must be positive')
    try:
        problem = asyncio.run(run(args.port, args.count))
    except KeyboardInterrupt:
        return 130
    if problem is not None:
        print(f'wire: {problem}', file=sys.stderr, flush=True)
        return 1
    return 0


if __name__ == '__main__':
    sys.exit(main())
