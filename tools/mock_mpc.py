#!/usr/bin/env python3
"""
SIMULATED MPC Remote Screen server (protocol v2) for tests and for trying the app without hardware.

It is NOT the MPC firmware. It implements the server side of the publicly described protocol
independently (Python standard library only; PBKDF2 via hashlib) so that the Kotlin client is checked
against a second implementation:

  * Hello "RSCR" v2 with server-proof flag, PBKDF2/HMAC password proof, AuthResult with server proof
  * ServerInit (default 1280x800 like the MPC Live II, 32 bpp), DeviceInfo
  * FrameUpdate at --fps with raw, solid and LZ4-block rectangles; waits for ACKs (bounded in flight)
  * Ping/Pong both ways
  * AudioControl -> AudioFormat (PCM16) + AudioPacket stream: a click ("pad hit") every
    --click-interval seconds, optional sine; clock drift (--drift-ppm) and network jitter (--jitter-ms)
  * On each click, after --screen-latency-ms, a white square appears on screen (to test calibration)

Usage: python3 mock_mpc.py --port 7447 --password test1234
"""
import argparse
import hashlib
import hmac
import math
import os
import random
import socket
import struct
import sys
import threading
import time

MSG = dict(HELLO=1, AUTH=2, AUTH_RESULT=3, SERVER_INIT=4, FRAME_UPDATE=5, ACK=6, REFRESH=7, SET_OPTIONS=8,
           PING=9, PONG=10, BYE=11, INPUT=12, AUDIO_CONTROL=13, AUDIO_FORMAT=14, AUDIO_PACKET=15, DEVICE_INFO=16)


def env(t, payload):
    return struct.pack('<BI', t, len(payload)) + payload


def short_str(s):
    b = s.encode('utf-8')[:255]
    return bytes([len(b)]) + b


def lz4_block_compress(data: bytes) -> bytes:
    """Tiny greedy LZ4 block compressor (independent of the Kotlin one)."""
    n = len(data)
    out = bytearray()
    table = {}
    anchor = 0
    i = 0

    def wlen(v):
        while v >= 255:
            out.append(255)
            v -= 255
        out.append(v)

    while i + 12 <= n:
        key = data[i:i + 4]
        ref = table.get(key)
        table[key] = i
        if ref is not None and i - ref <= 65535:
            m = 4
            while i + m < n - 5 and data[ref + m] == data[i + m]:
                m += 1
            lit = i - anchor
            out.append((min(lit, 15) << 4) | min(m - 4, 15))
            if lit >= 15:
                wlen(lit - 15)
            out += data[anchor:i]
            out += struct.pack('<H', i - ref)
            if m - 4 >= 15:
                wlen(m - 4 - 15)
            i += m
            anchor = i
        else:
            i += 1
    lit = n - anchor
    out.append(min(lit, 15) << 4)
    if lit >= 15:
        wlen(lit - 15)
    out += data[anchor:]
    return bytes(out)


class Session:
    def __init__(self, conn, args):
        self.c = conn
        self.a = args
        self.lock = threading.Lock()
        self.alive = True
        self.audio_on = False
        self.audio_mask = 0
        self.acked = 0
        self.sent_id = 0
        self.fps = args.fps
        self.w, self.h = args.width, args.height
        self.fb = bytearray(self.w * self.h * 4)  # BGRX little-endian words: B,G,R,X
        self.click_times = []  # local monotonic times of clicks (for the screen flash)
        self.stats = dict(acks=0, pongs=0, inputs=0)

    def send(self, t, p):
        data = env(t, p)
        if self.a.jitter_ms > 0 and t == MSG['AUDIO_PACKET']:
            time.sleep(random.random() * self.a.jitter_ms / 1000.0)
        with self.lock:
            self.c.sendall(data)

    def recv_exact(self, n):
        b = bytearray()
        while len(b) < n:
            chunk = self.c.recv(n - len(b))
            if not chunk:
                raise EOFError()
            b += chunk
        return bytes(b)

    def recv_msg(self):
        t, n = struct.unpack('<BI', self.recv_exact(5))
        return t, self.recv_exact(n) if n else b''

    def handshake(self):
        server_nonce = os.urandom(16)
        self.send(MSG['HELLO'], b'RSCR' + struct.pack('<HH', 2, 1) + server_nonce)
        t, p = self.recv_msg()
        if t != MSG['AUTH'] or len(p) < 48:
            raise ValueError('expected Auth')
        client_nonce, proof = p[:16], p[16:48]
        self.screen_mask = p[48] if len(p) > 48 else 0x1f
        key = hashlib.pbkdf2_hmac('sha256', self.a.password.encode('utf-8'), b'remote-screen/v1', 10000, 32)
        expected = hmac.new(key, b'RSCR-client' + server_nonce + client_nonce, hashlib.sha256).digest()
        if not hmac.compare_digest(expected, proof):
            self.send(MSG['AUTH_RESULT'], b'\x00' + short_str('wrong password'))
            raise PermissionError('wrong password')
        sp = hmac.new(key, b'RSCR-server' + server_nonce + client_nonce, hashlib.sha256).digest()
        if self.a.bad_server_proof:
            sp = bytes(32)
        self.send(MSG['AUTH_RESULT'], b'\x01' + sp)
        # 32 bpp, red at bit 16, green at 8, blue at 0 (bytes in memory: B G R X)
        init = struct.pack('<HH', self.w, self.h) + bytes([32, 16, 8, 8, 8, 0, 8]) + short_str('MPC Live II (SIMULATA)') + bytes([0, 0x01, 1])
        self.send(MSG['SERVER_INIT'], init)
        self.send(MSG['DEVICE_INFO'], short_str('MPC Live II (simulated)') + short_str('SIM-0000') + short_str('3.10.1-mock'))

    def reader(self):
        try:
            while self.alive:
                t, p = self.recv_msg()
                if t == MSG['ACK']:
                    self.acked = max(self.acked, struct.unpack('<I', p)[0])
                    self.stats['acks'] += 1
                elif t == MSG['PING']:
                    self.send(MSG['PONG'], p)
                elif t == MSG['PONG']:
                    self.stats['pongs'] += 1
                elif t == MSG['SET_OPTIONS']:
                    if p[0]:
                        self.fps = min(self.a.fps, p[0])
                elif t == MSG['AUDIO_CONTROL']:
                    self.audio_mask = p[1] if len(p) > 1 else 1
                    self.audio_on = p[0] != 0
                elif t == MSG['REFRESH']:
                    self.full_refresh = True
                elif t == MSG['INPUT']:
                    self.stats['inputs'] += 1
                elif t == MSG['BYE']:
                    break
        except (EOFError, OSError):
            pass
        self.alive = False

    def fill(self, x, y, w, h, rgb):
        r, g, b = rgb
        px = bytes([b, g, r, 0]) * w
        for row in range(y, y + h):
            o = (row * self.w + x) * 4
            self.fb[o:o + w * 4] = px

    def rect_bytes(self, x, y, w, h):
        out = bytearray()
        for row in range(y, y + h):
            o = (row * self.w + x) * 4
            out += self.fb[o:o + w * 4]
        return bytes(out)

    def video_loop(self):
        frame = 0
        self.full_refresh = True
        sq = 160
        last = None
        flash_until = 0
        while self.alive:
            t0 = time.monotonic()
            if self.sent_id - self.acked > 8:  # flow control like a real server would
                time.sleep(0.005)
                continue
            rects = []
            if self.full_refresh:
                self.fill(0, 0, self.w, self.h, (24, 24, 28))
                rects.append(('solid', 0, 0, self.w, self.h, (24, 24, 28)))
                self.full_refresh = False
            # moving square (LZ4 rect) + flashing "pad" square (solid) after clicks
            x = int((frame * 8) % (self.w - sq))
            y = (self.h - sq) // 2
            if last is not None:
                lx, ly = last
                self.fill(lx, ly, sq, sq, (24, 24, 28))
                rects.append(('raw', lx, ly, sq, sq, None))
            self.fill(x, y, sq, sq, (220, 30, 40))
            for yy in range(y + 10, y + sq - 10, 20):
                self.fill(x + 10, yy, sq - 20, 4, (255, 255, 255))
            rects.append(('lz4', x, y, sq, sq, None))
            last = (x, y)
            now = time.monotonic()
            due = [c for c in self.click_times if now >= c + self.a.screen_latency_ms / 1000.0]
            if due:
                self.click_times = [c for c in self.click_times if c not in due]
                flash_until = now + 0.08
                rects.append(('solid', 40, 40, 120, 120, (255, 255, 255)))
                self.fill(40, 40, 120, 120, (255, 255, 255))
            elif flash_until and now > flash_until:
                flash_until = 0
                rects.append(('solid', 40, 40, 120, 120, (24, 24, 28)))
                self.fill(40, 40, 120, 120, (24, 24, 28))
            payload = bytearray()
            body = bytearray()
            for kind, rx, ry, rw, rh, col in rects:
                if kind == 'solid':
                    data = bytes([col[2], col[1], col[0], 0])
                    codec = 3
                elif kind == 'lz4' and (self.screen_mask & 2):
                    data = lz4_block_compress(self.rect_bytes(rx, ry, rw, rh))
                    codec = 1
                else:
                    data = self.rect_bytes(rx, ry, rw, rh)
                    codec = 0
                body += struct.pack('<HHHHBBI', rx, ry, rw, rh, codec, 0, len(data)) + data
            self.sent_id += 1
            payload += struct.pack('<IBH', self.sent_id, 0, len(rects)) + body
            try:
                self.send(MSG['FRAME_UPDATE'], bytes(payload))
            except OSError:
                break
            frame += 1
            dt = 1.0 / max(1, self.fps) - (time.monotonic() - t0)
            if dt > 0:
                time.sleep(dt)

    def audio_loop(self):
        rate, ch, per = self.a.rate, 2, self.a.packet_frames
        index = 0
        started = None
        format_sent = False
        click_every = int(self.a.click_interval * rate)
        click_len = int(0.03 * rate)
        drift = 1.0 + self.a.drift_ppm * 1e-6
        while self.alive:
            if not self.audio_on:
                format_sent = False
                started = None
                time.sleep(0.01)
                continue
            if not format_sent:
                self.send(MSG['AUDIO_FORMAT'], struct.pack('<IBB', rate, ch, 0))
                format_sent = True
            if started is None:
                started = time.monotonic()
                base_index = index
            # Emit a packet once all its samples "exist" on the (drifting) MPC clock.
            due = started + (index + per - base_index) / (rate * drift)
            now = time.monotonic()
            if now < due:
                time.sleep(min(0.002, due - now))
                continue
            samples = bytearray()
            for f in range(per):
                n = index + f
                v = 0.0
                if self.a.sine:
                    v += 0.1 * math.sin(2 * math.pi * 440 * n / rate)
                k = n % click_every
                if k < click_len:
                    v += 0.8 * math.exp(-k / (0.004 * rate)) * (1 if (k // 3) % 2 == 0 else -1)
                    if k == 0:
                        self.click_times.append(time.monotonic())
                s = max(-32768, min(32767, int(v * 32767)))
                samples += struct.pack('<hh', s, s)
            try:
                self.send(MSG['AUDIO_PACKET'], struct.pack('<QH', index, per) + bytes(samples))
            except OSError:
                break
            index += per

    def ping_loop(self):
        while self.alive:
            time.sleep(2)
            try:
                self.send(MSG['PING'], struct.pack('<Q', time.monotonic_ns()))
            except OSError:
                break

    def run(self):
        try:
            self.handshake()
        except Exception as e:  # noqa
            print('handshake failed:', e, file=sys.stderr, flush=True)
            self.c.close()
            return
        print('client authenticated', flush=True)
        threads = [threading.Thread(target=f, daemon=True) for f in (self.reader, self.video_loop, self.audio_loop, self.ping_loop)]
        for t in threads:
            t.start()
        deadline = time.monotonic() + self.a.drop_after if self.a.drop_after > 0 else None
        while self.alive:
            time.sleep(0.05)
            if deadline and time.monotonic() > deadline:
                print('simulating connection drop', flush=True)
                break
        self.alive = False
        try:
            self.c.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.c.close()
        print('session ended', self.stats, flush=True)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--host', default='0.0.0.0')
    ap.add_argument('--port', type=int, default=7447)
    ap.add_argument('--password', default='test1234')
    ap.add_argument('--width', type=int, default=1280)
    ap.add_argument('--height', type=int, default=800)
    ap.add_argument('--fps', type=int, default=30)
    ap.add_argument('--rate', type=int, default=48000)
    ap.add_argument('--packet-frames', type=int, default=240)
    ap.add_argument('--click-interval', type=float, default=0.5)
    ap.add_argument('--sine', action='store_true')
    ap.add_argument('--drift-ppm', type=float, default=0.0)
    ap.add_argument('--jitter-ms', type=float, default=0.0)
    ap.add_argument('--screen-latency-ms', type=float, default=40.0)
    ap.add_argument('--drop-after', type=float, default=0.0, help='close each session after N seconds')
    ap.add_argument('--bad-server-proof', action='store_true')
    ap.add_argument('--once', action='store_true')
    a = ap.parse_args()
    srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    srv.bind((a.host, a.port))
    srv.listen(4)
    print(f'mock MPC listening on {a.host}:{srv.getsockname()[1]}', flush=True)
    while True:
        conn, addr = srv.accept()
        conn.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        s = Session(conn, a)
        if a.once:
            s.run()
            break
        threading.Thread(target=s.run, daemon=True).start()


if __name__ == '__main__':
    main()
