"""Fault injection between a phone and the CarLife HU emulator. Loopback only.

    python -m pytest tools/headunit-emulator/tests/test_faultproxy.py
"""
from __future__ import annotations

import socket
import sys
import threading
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))
sys.path.insert(0, str(Path(__file__).resolve().parent))

import carlife_hu as C                                           # noqa: E402
import faultproxy as F                                           # noqa: E402
from test_carlife_hu import FakePhone, MD_INFO_BODY, start_hu   # noqa: E402


def through(hu, faults: F.Faults, sessions: int = 1) -> F.FaultProxy:
    return F.FaultProxy(("127.0.0.1", hu.port), faults, sessions=sessions).start()


def auth(b: FakePhone):
    b.send_cmd(C.MD_INFO, MD_INFO_BODY)
    b.pump(lambda m: C.HU_AUTHEN_REQUEST in [x[1] for x in m])
    rnd = C.pb_get_str(C.pb_parse([x[2] for x in b.msgs if x[1] == C.HU_AUTHEN_REQUEST][0]), 1)
    b.send_cmd(C.MD_AUTHEN_RESPONSE, C.pb_str(1, C.auth_expected("HUAWEI", "ADY-LX9", "31", rnd.split(";", 1)[1])))
    b.pump(lambda m: C.HU_AUTHEN_RESULT in [x[1] for x in m])


def test_options_and_validation():
    a = F.parse_args(["--chop", "up=3", "--stall", "down@5+3", "--kbps", "up=800", "--corrupt", "up@1000",
                      "--cut-after", "20", "--cut-bytes", "down=5000", "--sessions", "7"])
    f = F.parse_faults(a)
    assert f.chop == {"up": 3} and f.stalls == [("down", 5.0, 3.0)] and f.kbps == {"up": 800.0}
    assert f.corrupt == [("up", 1000)] and f.cut_after == 20 and f.cut_bytes == {"down": 5000} and a.sessions == 7
    for bad in (F.Faults(chop={"side": 1}), F.Faults(chop={"up": 0}), F.Faults(kbps={"down": 0}),
                F.Faults(stalls=[("up", -1, 1)])):
        try:
            bad.validate()
        except ValueError:
            continue
        raise AssertionError(f"{bad} must fail")


def test_any_split_of_the_stream_keeps_the_handshake():
    hu, t, res, _ = start_hu(2.0)
    p = through(hu, F.Faults(chop={"up": 3, "down": 5}))
    b = FakePhone(p.port)
    auth(b)
    assert [x[2] for x in b.msgs if x[1] == C.HU_AUTHEN_RESULT][0] == C.pb_int(1, 1)
    t.join(10)
    b.s.close()
    p.close()
    assert res["auth"] == "AUTH OK"


def test_stalled_link_delays_but_does_not_break():
    hu, t, res, _ = start_hu(3.0)
    p = through(hu, F.Faults(stalls=[("down", 0.0, 0.6)]))
    t0 = time.monotonic()
    b = FakePhone(p.port)
    b.pump(lambda m: len(m) >= 1)
    assert time.monotonic() - t0 >= 0.5                     # HU_PROTOCOL_VERSION waited for the end of the hang
    auth(b)
    t.join(10)
    b.s.close()
    p.close()
    assert res["auth"] == "AUTH OK"
    assert p.stats[0].stalled_ms["down"] >= 500


def test_pulled_cable_ends_both_sides_promptly():
    hu, t, res, _ = start_hu(30.0)
    p = through(hu, F.Faults(cut_after=0.5))
    b = FakePhone(p.port)
    b.send_cmd(C.MD_INFO, MD_INFO_BODY)
    t0 = time.monotonic()
    gone = False
    b.s.settimeout(5)
    try:
        while not gone:
            gone = b.s.recv(65536) == b""
    except OSError:
        gone = True                                          # RST
    assert gone and time.monotonic() - t0 < 3
    t.join(5)
    assert not t.is_alive(), "HU must notice the cut, not wait for its duration"
    assert res["stop_reason"].startswith(("phone closed", "read error", "write error"))
    assert p.stats[0].end == "cut after 0.5 s"
    b.s.close()
    p.close()


def test_corrupted_header_is_reported_not_hung():
    hu, t, res, _ = start_hu(30.0)
    p = through(hu, F.Faults(corrupt=[("up", 2)]))           # the high byte of the first frame's channel number
    b = FakePhone(p.port)
    b.send_cmd(C.MD_INFO, MD_INFO_BODY)
    t.join(5)
    assert not t.is_alive()
    assert "bad outer header" in res["stop_reason"]
    assert p.stats[0].corrupted == 1
    b.s.close()
    p.close()


def test_throttle_limits_the_rate():
    sink = socket.socket()
    sink.bind(("127.0.0.1", 0))
    sink.listen(1)
    got = bytearray()

    def drain():
        c, _ = sink.accept()
        while True:
            d = c.recv(65536)
            if not d:
                break
            got.extend(d)
        c.close()

    th = threading.Thread(target=drain, daemon=True)
    th.start()
    p = F.FaultProxy(("127.0.0.1", sink.getsockname()[1]), F.Faults(kbps={"up": 400}, chop={"up": 1000})).start()
    s = socket.create_connection(("127.0.0.1", p.port))
    t0 = time.monotonic()
    s.sendall(b"x" * 20_000)                                 # 160 kbit at 400 kbit/s: no less than 0.4 s
    s.shutdown(socket.SHUT_WR)
    th.join(10)
    took = time.monotonic() - t0
    s.close()
    p.close()
    sink.close()
    assert len(got) == 20_000
    assert took >= 0.35, took


def test_100_plug_unplug_cycles_never_leave_a_stuck_session():
    """The emulator side: 100 connections, each cut in the middle of the handshake."""
    ports: list[int] = []
    hus = []

    def next_hu():
        hu, t, res, _ = start_hu(30.0)
        hus.append((t, res))
        ports.append(hu.port)
        return ("127.0.0.1", hu.port)

    before = threading.active_count()
    p = F.FaultProxy(next_hu, F.Faults(cut_bytes={"down": 40}), sessions=100).start()
    for i in range(100):
        b = FakePhone(p.port)
        b.send_cmd(C.MD_INFO, MD_INFO_BODY)
        b.s.settimeout(5)
        try:
            while b.s.recv(65536):
                pass
        except OSError:
            pass
        b.s.close()
    p.thread.join(30)
    assert not p.thread.is_alive()
    assert len(p.stats) == 100 and all(s.end == "cut after 40 B down" for s in p.stats)
    for t, res in hus:
        t.join(5)
        assert not t.is_alive(), "stuck head-unit session"
        assert res["stop_reason"].startswith(("phone closed", "read error", "write error"))
    deadline = time.monotonic() + 5
    while threading.active_count() > before + 2 and time.monotonic() < deadline:
        time.sleep(0.05)
    assert threading.active_count() <= before + 2
