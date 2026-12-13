"""Fault-injecting TCP proxy between the phone and the CarLife head unit.

    phone (debug-TCP) -> faultproxy :7241 -> carlife_hu.py :7240

"up" is phone -> head unit, "down" is head unit -> phone. Faults:
  --chop up=3            forward in pieces of at most N bytes (framing must survive any split)
  --stall down@5+3       stop forwarding "down" 5 s after connect, for 3 s (a hanging link; bytes are kept)
  --kbps up=800          throttle a direction
  --corrupt up@1000      flip byte number 1000 of the "up" stream (desync must be reported, not hang)
  --cut-after 20         abort both sides (RST) 20 s after connect: a pulled cable
  --cut-bytes down=5000  abort after N bytes in a direction (deterministic cut)
  --sessions 100         accept N connections one after another (plug/unplug cycles)

Stand: run carlife_hu.py as usual, run this with --target 127.0.0.1:7240 --listen 7241 and point the phone's
debug transport at 7241 (adb reverse tcp:7241 tcp:7241). Only the standard library is used.
"""
from __future__ import annotations

import argparse
import socket
import struct
import sys
import threading
import time
from dataclasses import dataclass, field
from typing import Callable

DIRS = ("up", "down")


@dataclass
class Faults:
    chop: dict = field(default_factory=dict)          # dir -> max piece
    stalls: list = field(default_factory=list)        # (dir, at_s, for_s)
    kbps: dict = field(default_factory=dict)          # dir -> kbit/s
    corrupt: list = field(default_factory=list)       # (dir, offset)
    cut_after: float | None = None
    cut_bytes: dict = field(default_factory=dict)     # dir -> bytes

    def validate(self) -> "Faults":
        for d in list(self.chop) + list(self.kbps) + list(self.cut_bytes) + [s[0] for s in self.stalls] + [c[0] for c in self.corrupt]:
            if d not in DIRS:
                raise ValueError(f"direction must be up or down, got {d!r}")
        if any(v < 1 for v in self.chop.values()) or any(v <= 0 for v in self.kbps.values()):
            raise ValueError("chop >= 1 and kbps > 0 expected")
        if any(a < 0 or f < 0 for _, a, f in self.stalls) or any(o < 0 for _, o in self.corrupt):
            raise ValueError("stall and corrupt need non-negative numbers")
        return self


@dataclass
class SessionStats:
    n: int
    bytes: dict = field(default_factory=lambda: {"up": 0, "down": 0})
    stalled_ms: dict = field(default_factory=lambda: {"up": 0, "down": 0})
    corrupted: int = 0
    end: str = ""
    duration: float = 0.0


def _abort(s: socket.socket | None):
    """Close with RST, as a pulled cable looks to the other side."""
    if s is None:
        return
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
    except OSError:
        pass
    try:
        # shutdown wakes recv in another thread: without it close() on Linux waits for recv to return, and the break is not seen
        s.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass
    try:
        s.close()
    except OSError:
        pass


class FaultProxy:
    def __init__(self, target: Callable[[], tuple[str, int]] | tuple[str, int], faults: Faults | None = None,
                 listen: tuple[str, int] = ("127.0.0.1", 0), sessions: int = 1, log: Callable[[str], None] | None = None):
        self.target = target if callable(target) else (lambda t=target: t)
        self.f = (faults or Faults()).validate()
        self.sessions = sessions
        self.log = log or (lambda m: None)
        self.srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(listen)
        self.srv.listen(1)
        self.port = self.srv.getsockname()[1]
        self.stats: list[SessionStats] = []
        self.stop = threading.Event()
        self.thread: threading.Thread | None = None

    # --- lifecycle ---

    def start(self) -> "FaultProxy":
        self.thread = threading.Thread(target=self.serve, name="faultproxy", daemon=True)
        self.thread.start()
        return self

    def close(self):
        self.stop.set()
        try:
            self.srv.close()
        except OSError:
            pass
        if self.thread:
            self.thread.join(5)

    def serve(self):
        try:
            for n in range(1, self.sessions + 1):
                if self.stop.is_set():
                    return
                self.srv.settimeout(0.2)
                while not self.stop.is_set():
                    try:
                        client, _ = self.srv.accept()
                        break
                    except socket.timeout:
                        continue
                else:
                    return
                self.run_session(n, client)
        except OSError:
            pass
        finally:
            try:
                self.srv.close()
            except OSError:
                pass

    # --- one connection ---

    def run_session(self, n: int, client: socket.socket):
        st = SessionStats(n)
        self.stats.append(st)
        t0 = time.monotonic()
        try:
            upstream = socket.create_connection(self.target(), timeout=5)
        except OSError as e:
            st.end = f"target unreachable: {e}"
            _abort(client)
            return
        upstream.settimeout(None)
        client.settimeout(None)
        done = threading.Event()
        lock = threading.Lock()

        def end(reason: str, rst: bool):
            with lock:
                if st.end:
                    return
                st.end = reason
            if rst:
                _abort(client)
                _abort(upstream)
            done.set()

        socks = {"up": (client, upstream), "down": (upstream, client)}
        eof = {"up": False, "down": False}

        def pump(d: str):
            src, dst = socks[d]
            piece = self.f.chop.get(d)
            kbps = self.f.kbps.get(d)
            corrupt = sorted(o for dd, o in self.f.corrupt if dd == d)
            limit = self.f.cut_bytes.get(d)
            off = 0
            try:
                while not done.is_set():
                    data = src.recv(65536)
                    if not data:
                        try:
                            dst.shutdown(socket.SHUT_WR)
                        except OSError:
                            pass
                        eof[d] = True
                        if all(eof.values()):
                            end("both sides closed", rst=False)
                        return
                    buf = bytearray(data)
                    for o in corrupt:
                        if off <= o < off + len(buf):
                            buf[o - off] ^= 0xFF
                            st.corrupted += 1
                    pos = 0
                    while pos < len(buf):
                        size = len(buf) - pos if piece is None else min(piece, len(buf) - pos)
                        if limit is not None:
                            size = min(size, max(0, limit - st.bytes[d]))
                            if size == 0:
                                end(f"cut after {limit} B {d}", rst=True)
                                return
                        self._wait_stalls(d, t0, st, done)
                        if done.is_set():
                            return
                        dst.sendall(bytes(buf[pos:pos + size]))
                        st.bytes[d] += size
                        pos += size
                        if kbps:
                            time.sleep(size * 8 / (kbps * 1000))
                    off += len(buf)
                    if limit is not None and st.bytes[d] >= limit:
                        end(f"cut after {limit} B {d}", rst=True)
                        return
            except OSError as e:
                end(f"{d} error: {e}", rst=True)

        threads = [threading.Thread(target=pump, args=(d,), name=f"faultproxy-{d}", daemon=True) for d in DIRS]
        for t in threads:
            t.start()
        if self.f.cut_after is not None:
            if not done.wait(self.f.cut_after):
                end(f"cut after {self.f.cut_after:g} s", rst=True)
        while not done.wait(0.1):
            if self.stop.is_set():
                end("proxy stopped", rst=True)
        for s in (client, upstream):
            try:
                s.close()
            except OSError:
                pass
        for t in threads:
            t.join(3)
        st.duration = time.monotonic() - t0
        self.log(f"session {n}: {st.end}; up {st.bytes['up']} B, down {st.bytes['down']} B, "
                 f"stalled {st.stalled_ms}, corrupted {st.corrupted}, {st.duration:.2f} s")

    def _wait_stalls(self, d: str, t0: float, st: SessionStats, done: threading.Event):
        for dd, at, dur in self.f.stalls:
            if dd != d:
                continue
            now = time.monotonic() - t0
            if at <= now < at + dur:
                wait = at + dur - now
                st.stalled_ms[d] += int(wait * 1000)
                done.wait(wait)


# --- CLI ---

def _kv(items: list[str], conv=int) -> dict:
    out = {}
    for it in items or []:
        d, _, v = it.partition("=")
        out[d] = conv(v)
    return out


def parse_faults(a) -> Faults:
    stalls = []
    for s in a.stall or []:
        d, _, rest = s.partition("@")
        at, _, dur = rest.partition("+")
        stalls.append((d, float(at), float(dur)))
    corrupt = []
    for c in a.corrupt or []:
        d, _, o = c.partition("@")
        corrupt.append((d, int(o)))
    return Faults(chop=_kv(a.chop), stalls=stalls, kbps=_kv(a.kbps, float), corrupt=corrupt,
                  cut_after=a.cut_after, cut_bytes=_kv(a.cut_bytes)).validate()


def parse_args(argv=None):
    p = argparse.ArgumentParser(description="CarLife fault-injecting proxy (phone <-> head unit)")
    p.add_argument("--listen", type=int, default=7241, help="port the phone connects to (default 7241)")
    p.add_argument("--target", default="127.0.0.1:7240", help="head unit host:port (default 127.0.0.1:7240)")
    p.add_argument("--chop", action="append", metavar="DIR=N")
    p.add_argument("--stall", action="append", metavar="DIR@AT+FOR")
    p.add_argument("--kbps", action="append", metavar="DIR=K")
    p.add_argument("--corrupt", action="append", metavar="DIR@OFFSET")
    p.add_argument("--cut-after", type=float, default=None, metavar="S")
    p.add_argument("--cut-bytes", action="append", metavar="DIR=N")
    p.add_argument("--sessions", type=int, default=1)
    return p.parse_args(argv)


def main(argv=None) -> int:
    a = parse_args(argv)
    host, _, port = a.target.rpartition(":")
    proxy = FaultProxy((host or "127.0.0.1", int(port)), parse_faults(a), listen=("0.0.0.0", a.listen),
                       sessions=a.sessions, log=print)
    print(f"faultproxy :{proxy.port} -> {a.target}, {a.sessions} session(s)")
    proxy.start()
    try:
        while proxy.thread.is_alive():
            proxy.thread.join(0.5)
    except KeyboardInterrupt:
        proxy.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
