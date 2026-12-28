#!/usr/bin/env python3
"""
Nook Signaling Relay Server

Forwards messages between the two devices of a room. It stores nothing and never
looks into the content. Compatible with the apps already installed.

Rules that keep the presence correct:
- every connection that ends, in any way, is removed and the partner is told at once
- a device that comes back replaces its own old connection, even if the room is full
- a connection that is silent for too long is closed
- the periodic "ping" carries the id of the partner, so both apps know that it is still there
- two phones of the same person never sit in a room together: that place is for the partner. The phone
  that the user has just taken in his hand ("take") replaces the other one, but it does not cut a call

Rules for the traffic, without anybody watching (class Traffic):
- as long as there is room for everybody, nobody is slowed down
- otherwise the pairs take turns: those who move much wait, those who move little go first
- voice and short messages never wait
- a file sent during a call goes first, otherwise the voice behind it would be late
- waiting only makes a file slower: nothing is thrown away and nobody is disconnected
"""
import argparse
import asyncio
import hashlib
import heapq
import hmac
import json
import logging
import os
import re
import socket
import time
from collections import deque
from urllib.parse import parse_qs, urlparse

import websockets
from dotenv import load_dotenv

try:
    from websockets.asyncio.server import serve      # websockets >= 13
except ImportError:
    from websockets.server import serve              # older versions

load_dotenv()

DEFAULT_KEY = 'default-secret-key-change-me'

CONFIG = {
    'host': os.getenv('RELAY_HOST', '0.0.0.0'),
    'port': int(os.getenv('RELAY_PORT', '8765')),
    'secret_key': os.getenv('SECRET_KEY', DEFAULT_KEY),
    # Heartbeat ("ping") cadence is adaptive: see heartbeat() for the full rationale.
    'call_heartbeat_interval': 5,    # seconds between pings while the room is in a call
    'idle_heartbeat_interval': 10,   # seconds between pings otherwise (spares the phone's radio)
    'call_ping_window': 15,          # a room counts as 'in a call' for the ping if voice was seen
                                     # in the last N s; MUST stay > the app's CALL_SILENCE (8 s)
    'silence_timeout': 30,      # a phone that sends nothing for so long is gone
    'stale_after': 12,          # in a full room, a phone silent for so long gives up its place
    'send_timeout': 20,         # a phone that does not accept data for so long is gone
    'max_room_size': 2,
    'max_rooms': 1000,
    'max_message_bytes': 1024 * 1024,
    'max_id_length': 200,
    'max_audio_bytes': 2000,    # one packet of a call
    'audio_backlog': 20,        # packets waiting for a slow phone: the oldest are thrown away
    'audio_bytes_per_s': 64 * 1024,     # of one phone: a call needs less than a tenth of it

    'max_mbit': float(os.getenv('RELAY_MAX_MBIT', '40')),   # files of all pairs together. 0 = no limit
    'heavy_mb': float(os.getenv('RELAY_HEAVY_MB', '300')),  # moved recently: from here on the pair waits longer
    'heavy_factor': 4,          # ...so many times longer, and only if others are waiting too
    'small_message': 2048,      # texts, receipts and commands do not wait
    'small_bytes_per_s': 64 * 1024,     # ...as long as they are not a trick to avoid the queue
    'call_file_bytes_per_s': 1024 * 1024,       # file sent during a call, more than NooK sends
    'backlog_bytes': 128 * 1024,        # of one phone: then it is not read any more until there is room
    'socket_buffer': 128 * 1024,        # otherwise the system collects many MB before we can slow down
    'usage_half_life': 1800,    # after so many seconds a pair counts for half
    'report_top': 3,            # pairs named in the report, only with their fingerprint
    'status_interval': 60,
}

logger = logging.getLogger('relay')

rooms = {}                      # room id -> {device id -> Connection}
start_time = time.time()


def short(value):
    """Ids are written to the log only as a short fingerprint"""
    return hashlib.sha256(value.encode()).hexdigest()[:6]


class RateLimit:
    """How many bytes may pass per second, with at most one second in advance"""
    def __init__(self, bytes_per_s):
        self.rate = bytes_per_s
        self.free = float(bytes_per_s)
        self.at = time.monotonic()

    def refill(self):
        now = time.monotonic()
        self.free = min(self.rate, self.free + (now - self.at) * self.rate)
        self.at = now

    def take(self, size):
        self.refill()
        if self.free < size:
            return False
        self.free -= size
        return True


class Traffic:
    """
    Decides who may send now. Fair queueing: every pair has a clock that runs with the bytes it moves,
    and the pair whose clock is behind goes first. Whoever comes back after a pause gets no credit for it.
    """
    BURST_S = 0.1

    def __init__(self):
        self.rate = CONFIG['max_mbit'] * 1e6 / 8
        self.budget = self.rate * self.BURST_S
        self.at = time.monotonic()
        self.waiting = []                   # heap of (start on the common clock, order, room, size, event)
        self.order = 0
        self.clock = 0.0                    # the common clock
        self.clocks = {}                    # room id -> its clock
        self.usage = {}                     # room id -> [bytes, when]: fades with the time
        self.small = {}                     # room id -> RateLimit
        self.in_call = {}                   # room id -> [last voice packet, RateLimit]
        self.wake = asyncio.Event()
        # For the report
        self.minute = {}                    # room id -> bytes
        self.voice_minute = 0
        self.slowed_minute = set()          # rooms
        self.longest_wait = 0.0
        self.day = time.strftime('%Y-%m-%d')
        self.day_bytes = 0
        self.day_voice = 0
        self.day_rooms = set()

    # ---------- counting ----------

    def count(self, room_id, size):
        self.minute[room_id] = self.minute.get(room_id, 0) + size
        self.day_bytes += size
        self.day_rooms.add(short(room_id))
        self.usage[room_id] = [self.used(room_id) + size, time.monotonic()]

    def count_voice(self, room_id, size):
        call = self.in_call.get(room_id)
        if call is None:
            limit = min(CONFIG['call_file_bytes_per_s'], self.rate / 4)
            call = self.in_call[room_id] = [0.0, RateLimit(limit)]
        call[0] = time.monotonic()
        self.voice_minute += size
        self.day_voice += size

    def is_calling(self, room_id):
        """Voice in the last seconds"""
        call = self.in_call.get(room_id)
        return bool(call) and time.monotonic() - call[0] < 5

    def used(self, room_id):
        """Bytes of the last time, the old ones count less"""
        entry = self.usage.get(room_id)
        if not entry:
            return 0.0
        return entry[0] * 0.5 ** ((time.monotonic() - entry[1]) / CONFIG['usage_half_life'])

    # ---------- queue ----------

    async def permit(self, room_id, size):
        """Returns when the message may go on"""
        self.count(room_id, size)
        if self.rate <= 0:
            return
        if size <= CONFIG['small_message']:
            limit = self.small.get(room_id)
            if limit is None:
                limit = self.small[room_id] = RateLimit(CONFIG['small_bytes_per_s'])
            if limit.take(size):
                return

        call = self.in_call.get(room_id)
        if call and time.monotonic() - call[0] < 2 and call[1].take(size):
            self.budget -= size             # the others wait a little longer
            return

        is_heavy = self.used(room_id) > CONFIG['heavy_mb'] * 1e6
        start = max(self.clock, self.clocks.get(room_id, 0.0))
        self.clocks[room_id] = start + size * (CONFIG['heavy_factor'] if is_heavy else 1)
        event = asyncio.Event()
        self.order += 1
        heapq.heappush(self.waiting, (start, self.order, room_id, size, event))
        self.wake.set()
        since = time.monotonic()
        await event.wait()
        waited = time.monotonic() - since
        self.longest_wait = max(self.longest_wait, waited)
        if waited > 0.05:
            self.slowed_minute.add(room_id)

    async def run(self):
        """Gives the permits, as fast as the limit allows"""
        while True:
            if not self.waiting:
                self.wake.clear()
                await self.wake.wait()
            now = time.monotonic()
            self.budget = min(self.rate * self.BURST_S, self.budget + (now - self.at) * self.rate)
            self.at = now
            if self.budget <= 0:
                await asyncio.sleep(max(0.002, -self.budget / self.rate))
                continue
            start, _, _, size, event = heapq.heappop(self.waiting)
            self.clock = max(self.clock, start)
            self.budget -= size             # below zero with a big message: the next ones wait for it
            event.set()
            await asyncio.sleep(0)          # its next message must be in the queue before we choose again

    # ---------- report ----------

    def tidy(self):
        """Forgets the pairs that are not here any more, or that do not count"""
        for room_id in [r for r in self.usage if self.used(r) < 1e6 and r not in rooms]:
            del self.usage[room_id]
        for room_id in [r for r, c in self.clocks.items() if c <= self.clock]:
            del self.clocks[room_id]
        for by_room in (self.small, self.in_call):
            for room_id in [r for r in by_room if r not in rooms]:
                del by_room[room_id]

    def report(self, seconds):
        total = sum(self.minute.values())
        if total or self.voice_minute:
            top = sorted(self.minute.items(), key=lambda item: -item[1])[:CONFIG['report_top']]
            logger.info(
                "TRAFFIC %.1f MB (%.2f Mbit/s), voice %.2f MB, pairs slowed %d, longest wait %.1fs, top %s",
                total / 1e6, total * 8 / seconds / 1e6, self.voice_minute / 1e6, len(self.slowed_minute),
                self.longest_wait, " ".join(f"{short(r)}={b / 1e6:.1f}MB" for r, b in top) or "-")
        self.minute = {}
        self.voice_minute = 0
        self.slowed_minute = set()
        self.longest_wait = 0.0
        self.tidy()

        today = time.strftime('%Y-%m-%d')
        if today != self.day:
            self.report_day()
            self.day = today
            self.day_bytes = self.day_voice = 0
            self.day_rooms = set()

    def report_day(self):
        if self.day_bytes or self.day_voice:
            logger.warning("DAY %s: %.1f MB, voice %.1f MB, %d pairs",
                           self.day, self.day_bytes / 1e6, self.day_voice / 1e6, len(self.day_rooms))


traffic = None                  # needs the running loop: made in main()


OTHER_PHONE = 4001                      # code for the app: do not come back until the user wants it
SIDE = re.compile(r'~([12])$')          # end of the device id: on which side of the pair. Older apps have none.


class Connection:
    def __init__(self, websocket, room_id, device_id, session_id, take=False):
        self.websocket = websocket
        self.room_id = room_id
        self.device_id = device_id
        self.session_id = session_id
        self.take = take                    # the user is opening the chat on this phone
        side = SIDE.search(device_id)
        self.side = side.group(1) if side else None
        self.last_seen = time.monotonic()
        self.audio = deque(maxlen=CONFIG['audio_backlog'])
        self.audio_running = False
        self.audio_limit = RateLimit(CONFIG['audio_bytes_per_s'])
        self.messages = deque()             # from this phone, on their way to the partner
        self.message_bytes = 0
        self.messages_changed = asyncio.Event()
        self.messages_running = False
        self.is_paused = False              # we do not read it: it is silent only because of us

    def silent_for(self):
        return time.monotonic() - self.last_seen

    def is_registered(self):
        return rooms.get(self.room_id, {}).get(self.device_id) is self

    def peers(self):
        return [c for d, c in rooms.get(self.room_id, {}).items() if d != self.device_id]

    async def send(self, message):
        """Returns False, and drops the connection, if the message cannot be delivered"""
        text = message if isinstance(message, (str, bytes)) else json.dumps(message)
        try:
            await asyncio.wait_for(self.websocket.send(text), CONFIG['send_timeout'])
            return True
        except (asyncio.TimeoutError, websockets.exceptions.ConnectionClosed, OSError):
            drop(self, "not reachable")
            return False

    def send_audio(self, packet):
        """Does not wait: a slow phone loses old audio, and does not slow down the partner"""
        self.audio.append(packet)
        if not self.audio_running:
            self.audio_running = True
            run_in_background(self._flush_audio())

    async def _flush_audio(self):
        try:
            while self.audio and await self.send(self.audio.popleft()):
                pass
        finally:
            self.audio_running = False

    async def forward(self, message):
        """
        Passes a message on to the partner, in order. Returns at once, so that the voice behind it does not
        wait: only if too much is waiting the phone is not read any more, and slows down by itself.
        """
        self.messages.append(message)
        self.message_bytes += len(message)
        if not self.messages_running:
            self.messages_running = True
            run_in_background(self._forward_all())
        while self.message_bytes > CONFIG['backlog_bytes'] and self.messages_running:
            self.is_paused = True
            self.messages_changed.clear()
            await self.messages_changed.wait()
        if self.is_paused:
            self.is_paused = False
            self.last_seen = time.monotonic()

    async def _forward_all(self):
        try:
            while self.messages:
                message = self.messages[0]
                peers = self.peers()
                if peers:
                    await traffic.permit(self.room_id, len(message))
                    for peer in self.peers():
                        await peer.send(message)
                self.messages.popleft()
                self.message_bytes -= len(message)
                self.messages_changed.set()
        finally:
            self.messages_running = False
            self.messages_changed.set()

    async def finish_forwarding(self):
        """The last messages before the end of the connection are not lost"""
        deadline = time.monotonic() + CONFIG['send_timeout']
        while self.messages_running and self.peers() and time.monotonic() < deadline:
            self.messages_changed.clear()
            try:
                await asyncio.wait_for(self.messages_changed.wait(), 1)
            except asyncio.TimeoutError:
                pass

    def __str__(self):
        return f"{short(self.device_id)}@{short(self.room_id)}"


background = set()


def run_in_background(coroutine):
    task = asyncio.create_task(coroutine)
    background.add(task)
    task.add_done_callback(background.discard)


async def close_quietly(websocket, code, reason):
    try:
        await websocket.close(code, reason)
    except Exception:
        pass


def unregister(conn):
    """Removes the connection and tells the partner. Safe to call more than once."""
    if not conn.is_registered():
        return                                       # already gone, or replaced by a newer one
    room = rooms[conn.room_id]
    del room[conn.device_id]
    remaining = list(room.values())
    if not room:
        del rooms[conn.room_id]
    logger.info("LEFT %s, %d in room", conn, len(remaining))
    for peer in remaining:
        run_in_background(peer.send({
            "type": "peer-left",
            "deviceId": conn.device_id,
            "roomSize": len(remaining),
            "timestamp": time.time(),
        }))


def drop(conn, reason, code=1001):
    unregister(conn)
    run_in_background(close_quietly(conn.websocket, code, reason))


def limit_buffer(websocket):
    transport = getattr(websocket, "transport", None)
    sock = transport.get_extra_info("socket") if transport else None
    if sock:
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, CONFIG['socket_buffer'])
        except OSError:
            pass


def verify_token(device_id, token):
    expected = hmac.new(CONFIG['secret_key'].encode(), device_id.encode(), hashlib.sha256).hexdigest()[:16]
    return hmac.compare_digest(expected.encode(), (token or '').encode())


async def register(conn):
    """Returns False if the room has no place"""
    if conn.room_id not in rooms and len(rooms) >= CONFIG['max_rooms']:
        await close_quietly(conn.websocket, 1013, "Too many rooms")
        return False

    # Another phone of the same person
    twins = [c for c in rooms.get(conn.room_id, {}).values()
             if conn.side and c.side == conn.side and c.device_id != conn.device_id]
    for twin in twins:
        is_gone = twin.silent_for() >= CONFIG['stale_after']
        if not is_gone and (not conn.take or traffic.is_calling(conn.room_id)):
            logger.info("OTHER PHONE is in use, rejected %s", conn)
            await close_quietly(conn.websocket, OTHER_PHONE, "Other phone")
            return False
    for twin in twins:
        logger.info("OTHER PHONE takes the place of %s", twin)
        drop(twin, "Other phone", OTHER_PHONE)

    room = rooms.setdefault(conn.room_id, {})
    old = room.get(conn.device_id)

    if old is None and len(room) >= CONFIG['max_room_size']:
        stale = max(room.values(), key=Connection.silent_for)
        if stale.silent_for() < CONFIG['stale_after']:
            logger.warning("ROOM FULL, rejected %s", conn)
            await close_quietly(conn.websocket, 1008, "Room full")
            return False
        drop(stale, "Replaced")
        room = rooms.setdefault(conn.room_id, {})

    room[conn.device_id] = conn
    if old is not None:
        logger.info("BACK %s, old connection replaced", conn)
        run_in_background(close_quietly(old.websocket, 1000, "Replaced"))

    peers = conn.peers()
    logger.info("JOINED %s, %d in room", conn, len(room))
    await conn.send({
        "type": "room-state",
        "peers": [p.device_id for p in peers],
        "roomSize": len(room),
        "timestamp": time.time(),
    })
    for peer in peers:
        await peer.send({
            "type": "peer-joined",
            "deviceId": conn.device_id,
            "sessionId": conn.session_id,
            "roomSize": len(room),
            "timestamp": time.time(),
        })
    return True


async def heartbeat(conn):
    # -------------------------------------------------------------------------
    # Adaptive ping cadence (why it is done this way).
    #
    # The relay sends a small "ping" to each connected phone; the app answers
    # "pong". The ping also carries the partner's id, so each side quickly knows
    # the other is present, and the silence between pings is how a dead link is
    # noticed. On a phone the real cost of a ping is NOT its size (a few bytes,
    # lost anyway in the TCP/IP + TLS + WebSocket framing of ~70 bytes): it is
    # that every packet wakes the mobile radio out of its low-power state and
    # keeps it "warm" for a while. So the lever that saves battery is the
    # INTERVAL, not the payload.
    #
    # Therefore:
    #   - in a call  -> ping every 5 s  (fast presence and fast drop detection)
    #   - otherwise  -> ping every 10 s (half the radio wake-ups when a chat is
    #                   connected but idle)
    #
    # The 5 s in a call is not negotiable: the app declares a call dead after
    # CALL_SILENCE = 8 s of relay silence (and uses 10 s at call entry, 6.5 s in
    # isRelaySilent). The in-call ping must stay well below those, hence 5 s.
    # Outside a call those thresholds are never consulted, and a truly dead idle
    # socket is caught by the WebSocket protocol ping (OkHttp, 30 s) and by
    # silence_timeout (30 s) here; 10 s is also well under the 30-60 s idle
    # timeout of mobile NATs, so the connection is not silently dropped.
    #
    # Deciding "in a call" by recent voice is safe because NooK streams audio
    # CONTINUOUSLY during a call (even silence/mute is sent, encrypted like the
    # voice: see PhoneAudio.kt) - there is no silence suppression. So a room that
    # is in a call always has voice within the last second. We use a 15 s window
    # (call_ping_window, > the app's 8 s) so that even a brief packet loss never
    # relaxes the ping to 10 s while a call is still up; by the time 15 s pass
    # with no audio at all, the call is already over (the app itself gives up a
    # silent call after 8 s). Invariant: call_ping_window > CALL_SILENCE, and
    # call_heartbeat_interval < CALL_SILENCE.
    # -------------------------------------------------------------------------
    while conn.is_registered():
        call = traffic.in_call.get(conn.room_id) if traffic else None
        in_call = bool(call) and time.monotonic() - call[0] < CONFIG['call_ping_window']
        interval = CONFIG['call_heartbeat_interval'] if in_call else CONFIG['idle_heartbeat_interval']
        await asyncio.sleep(interval)
        if not conn.is_paused and conn.silent_for() > CONFIG['silence_timeout']:
            logger.info("SILENT %s for %ds", conn, conn.silent_for())
            drop(conn, "Silent")
            return
        ping = {"type": "ping", "ts": time.time()}
        peers = conn.peers()
        if peers:
            ping["deviceId"] = peers[0].device_id    # tells the app that the partner is still here
        await conn.send(ping)


async def handle_message(conn, message):
    """Returns False if the connection must end"""
    conn.last_seen = time.monotonic()

    if isinstance(message, bytes):                   # voice, encrypted by the phones
        if len(message) <= CONFIG['max_audio_bytes'] and conn.audio_limit.take(len(message)):
            traffic.count_voice(conn.room_id, len(message))
            for peer in conn.peers():
                peer.send_audio(message)
        return True

    try:
        data = json.loads(message)
    except (ValueError, RecursionError):
        return True
    if not isinstance(data, dict):
        return True

    kind = data.get("type", "unknown")
    if kind == "pong":
        return True

    if kind == "ping":
        await conn.send({"type": "pong", "ts": time.time()})
        return True

    if kind == "reconnect":
        await conn.send({"type": "reconnect_ack", "deviceId": conn.device_id, "timestamp": time.time()})
        return True

    if kind == "list_members":
        members = [conn.device_id] + [p.device_id for p in conn.peers()]
        await conn.send({
            "type": "list_members",
            "roomId": conn.room_id,
            "members": members,
            "deviceCount": len(members),
            "timestamp": time.time(),
        })
        return True

    if kind == "leave":
        return False

    # The app believes that it is in another room: its messages would reach the wrong person
    room_in_message = data.get("roomId")
    if room_in_message and room_in_message != conn.room_id:
        logger.warning("WRONG ROOM in %s from %s, closing", kind, conn)
        unregister(conn)
        await close_quietly(conn.websocket, 4000, "Wrong room")     # the app connects again
        return False

    await conn.forward(message)
    return True


async def handle_connection(websocket, path):
    params = parse_qs(urlparse(path).query)
    room_id, device_id, token, session_id, take = (
        params.get(name, [''])[0] for name in ('room', 'device', 'token', 'session', 'take'))

    if not room_id or not device_id or max(len(room_id), len(device_id)) > CONFIG['max_id_length']:
        await close_quietly(websocket, 1008, "Missing room or device ID")
        return
    if not verify_token(device_id, token):
        logger.warning("AUTH FAILED")
        await close_quietly(websocket, 1008, "Authentication failed")
        return

    limit_buffer(websocket)
    conn = Connection(websocket, room_id, device_id, session_id, take == "1")
    beat = None
    try:
        if not await register(conn):
            return
        beat = asyncio.create_task(heartbeat(conn))
        async for message in websocket:
            if not conn.is_registered() or not await handle_message(conn, message):
                break
    except websockets.exceptions.ConnectionClosed:
        pass
    finally:
        # Always: a normal end of the connection raises no exception
        if beat:
            beat.cancel()
        await conn.finish_forwarding()
        unregister(conn)
        await close_quietly(websocket, 1000, "Bye")


async def handler(websocket, path=None):
    if path is None:                                 # the place of the path depends on the version
        request = getattr(websocket, "request", None)
        path = request.path if request else websocket.path
    if path in ("/health", "/stats"):
        await websocket.send(json.dumps({
            "status": "ok",
            "rooms": len(rooms),
            "devices": sum(len(r) for r in rooms.values()),
            "uptime": int(time.time() - start_time),
        }))
        return
    await handle_connection(websocket, path)


async def report_status():
    while True:
        await asyncio.sleep(CONFIG['status_interval'])
        if rooms:
            logger.info("STATUS %d rooms, %d devices", len(rooms), sum(len(r) for r in rooms.values()))
        traffic.report(CONFIG['status_interval'])


async def main():
    if CONFIG['secret_key'] == DEFAULT_KEY:
        logger.critical("SECRET_KEY is not set in .env: the relay is using the public default key!")
    global traffic
    traffic = Traffic()
    status = asyncio.create_task(report_status())
    dispatcher = asyncio.create_task(traffic.run()) if traffic.rate > 0 else None
    # ping_interval=None: heartbeat() does it, and does not cut a phone that is slowly receiving a file
    async with serve(handler, CONFIG['host'], CONFIG['port'],
                     max_size=CONFIG['max_message_bytes'], ping_interval=None):
        logger.warning("Relay listening on %s:%d, websockets %s, files at most %g Mbit/s",
                       CONFIG['host'], CONFIG['port'], websockets.__version__, CONFIG['max_mbit'])
        await asyncio.Future()
    status.cancel()
    if dispatcher:
        dispatcher.cancel()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description='Nook Signaling Relay Server')
    parser.add_argument('-v', '--verbose', action='store_true', help='Default level, kept for compatibility')
    parser.add_argument('-q', '--quiet', action='store_true', help='Only errors')
    parser.add_argument('--debug', action='store_true', help='Debug logging')
    args = parser.parse_args()
    level = logging.DEBUG if args.debug else logging.ERROR if args.quiet else logging.INFO
    logging.basicConfig(level=level, format='%(asctime)s %(levelname)s %(message)s', datefmt='%H:%M:%S')
    logging.getLogger('websockets').setLevel(logging.ERROR)   # its debug log contains addresses and tokens
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        pass