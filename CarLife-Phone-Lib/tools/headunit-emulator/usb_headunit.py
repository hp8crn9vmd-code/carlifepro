#!/usr/bin/env python3
"""The PC as the USB host of a CarLife head unit, for testing any phone app build (release included) over real USB.

Chain: carlife_hu.py (head unit, TCP :7240) <-> usb_headunit.py (USB host) <-> phone (AOA accessory) <-> the CarLife app.

The script does to the phone what a CarLife head unit does: the Android Open Accessory handshake with the strings
"Baidu" / "CarLife", waits for the phone to come back as an accessory (18D1:2D00 or 2D01 with adb), connects to
carlife_hu.py as the "phone" and moves bytes both ways without parsing them. The app on the phone sees the same
USB accessory as in a car, so this tests the real USB path that a release build uses.

    python carlife_hu.py --view          # first: the head unit window, listening on :7240
    python usb_headunit.py               # then: finds the phone over USB and switches it to accessory mode

The phone is found by its adb interface (USB debugging on) unless --vid/--pid name it.

Needs pyusb and libusb: `pip install pyusb libusb-package`.
- Windows: the accessory interface needs the WinUSB driver. After the first switch, in Zadig pick
  "Android Accessory Interface" (18D1:2D01, Interface 0) and install WinUSB. Leave the adb interface alone.
- Linux: run as root, or add a udev rule giving your user access to 18D1:2D00/2D01 and to the phone.
- macOS: works with the system libusb from Homebrew (`brew install libusb`).
"""
from __future__ import annotations

import argparse
import socket
import sys
import threading
import time

GOOGLE_VID = 0x18D1
AOA_PIDS = (0x2D00, 0x2D01)
REQ_GET_PROTOCOL, REQ_SEND_STRING, REQ_START = 51, 52, 53
# manufacturer, model, description, version, URI, serial. A CarLife app's accessory filter matches manufacturer and model.
STRINGS = ("Baidu", "CarLife", "CarLife bench head unit", "1.0.0", "https://github.com/hp8crn9vmd-code/carlife",
           "0000000012345678")
CHUNK = 16384
ADB_CLASS = (0xFF, 0x42, 0x01)  # vendor class, subclass 0x42, protocol 1: the adb interface


def log(msg: str) -> None:
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def usb_modules():
    try:
        import usb.core
        import usb.util
    except ImportError:
        sys.exit("pyusb is missing: pip install pyusb libusb-package")
    try:
        import libusb_package
        backend = libusb_package.get_libusb1_backend()
    except ImportError:  # Linux/macOS: the system libusb
        backend = None
    return usb.core, usb.util, backend


def has_adb_interface(dev) -> bool:
    try:
        for cfg in dev:
            for intf in cfg:
                if (intf.bInterfaceClass, intf.bInterfaceSubClass, intf.bInterfaceProtocol) == ADB_CLASS:
                    return True
    except Exception:  # noqa: BLE001 - a device we may not read is not the phone
        return False
    return False


def find_accessory(core, backend):
    for pid in AOA_PIDS:
        dev = core.find(idVendor=GOOGLE_VID, idProduct=pid, backend=backend)
        if dev is not None:
            return dev
    return None


def find_phone(core, backend, vid: int | None, pid: int | None):
    if vid is not None:
        dev = core.find(idVendor=vid, idProduct=pid, backend=backend) if pid is not None \
            else core.find(idVendor=vid, backend=backend)
        if dev is None:
            sys.exit(f"no USB device {vid:04x}:{pid or 0:04x}")
        return dev
    phones = [d for d in core.find(find_all=True, backend=backend) if has_adb_interface(d)]
    if not phones:
        sys.exit("no phone with USB debugging found. Connect the phone, allow debugging, or pass --vid/--pid")
    if len(phones) > 1:
        names = ", ".join(f"{d.idVendor:04x}:{d.idProduct:04x}" for d in phones)
        sys.exit(f"several phones found ({names}): pick one with --vid/--pid")
    return phones[0]


def switch_to_accessory(dev, util) -> None:
    proto = dev.ctrl_transfer(0xC0, REQ_GET_PROTOCOL, 0, 0, 2)
    ver = proto[0] | (proto[1] << 8)
    log(f"phone {dev.idVendor:04x}:{dev.idProduct:04x}, AOA protocol {ver}")
    if ver < 1:
        sys.exit("the phone does not support Android Open Accessory")
    for idx, s in enumerate(STRINGS):
        dev.ctrl_transfer(0x40, REQ_SEND_STRING, 0, idx, s.encode() + b"\0")
    dev.ctrl_transfer(0x40, REQ_START, 0, 0, None)
    log("AOA start sent, waiting for the phone to come back as an accessory")
    util.dispose_resources(dev)


def endpoints(dev, util):
    # No set_configuration: a repeated SET_CONFIGURATION resets the accessory function; the OS already chose it.
    intf = dev.get_active_configuration()[(0, 0)]
    util.claim_interface(dev, intf)
    ep_in = util.find_descriptor(intf, custom_match=lambda e: util.endpoint_direction(e.bEndpointAddress) == util.ENDPOINT_IN)
    ep_out = util.find_descriptor(intf, custom_match=lambda e: util.endpoint_direction(e.bEndpointAddress) == util.ENDPOINT_OUT)
    return ep_in, ep_out


def connect_hu(addr: str, deadline_s: float) -> socket.socket:
    host, port = addr.rsplit(":", 1)
    end = time.time() + deadline_s
    while True:
        try:
            sock = socket.create_connection((host, int(port)), timeout=2)
            sock.settimeout(None)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            return sock
        except OSError:
            if time.time() > end:
                sys.exit(f"carlife_hu.py is not listening on {addr}: start it first")
            time.sleep(0.3)


def main() -> None:
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--vid", type=lambda x: int(x, 16), default=None, help="phone USB vendor id in hex (default: auto)")
    p.add_argument("--pid", type=lambda x: int(x, 16), default=None, help="phone USB product id in hex")
    p.add_argument("--hu", default="127.0.0.1:7240", help="address of carlife_hu.py (default 127.0.0.1:7240)")
    a = p.parse_args()
    core, util, backend = usb_modules()

    dev = find_accessory(core, backend)
    if dev is None:
        switch_to_accessory(find_phone(core, backend, a.vid, a.pid), util)
        for _ in range(75):
            time.sleep(0.2)
            dev = find_accessory(core, backend)
            if dev is not None:
                break
        if dev is None:
            sys.exit("the phone did not come back in accessory mode (on Windows: WinUSB on the accessory interface, see --help)")
    log(f"accessory {dev.idVendor:04x}:{dev.idProduct:04x}")
    try:
        ep_in, ep_out = endpoints(dev, util)
    except core.USBError as e:
        sys.exit(f"cannot open the accessory interface: {e} (Windows: install WinUSB with Zadig; Linux: root or udev)")
    log(f"bulk in 0x{ep_in.bEndpointAddress:02x}, out 0x{ep_out.bEndpointAddress:02x}")

    sock = connect_hu(a.hu, 10)
    log(f"head unit {a.hu} connected")
    stop = threading.Event()
    stats = {"up": 0, "down": 0}

    def phone_to_hu():
        while not stop.is_set():
            try:
                data = ep_in.read(CHUNK, timeout=1000)
            except core.USBTimeoutError:
                continue
            except core.USBError as e:
                log(f"USB read: {e}")
                break
            if data:
                try:
                    sock.sendall(bytes(data))
                except OSError:
                    break
                stats["down"] += len(data)
        stop.set()

    def hu_to_phone():
        while not stop.is_set():
            try:
                data = sock.recv(CHUNK)
            except OSError:
                break
            if not data:
                log("the head unit closed the socket")
                break
            try:
                ep_out.write(data, timeout=5000)
            except core.USBError as e:
                log(f"USB write: {e}")
                break
            stats["up"] += len(data)
        stop.set()

    for f in (phone_to_hu, hu_to_phone):
        threading.Thread(target=f, daemon=True).start()
    t0 = time.time()
    try:
        while not stop.wait(5):
            log(f"{time.time() - t0:5.0f} s: HU->phone {stats['up']} B, phone->HU {stats['down']} B")
    except KeyboardInterrupt:
        stop.set()
    sock.close()
    util.dispose_resources(dev)
    log(f"total: HU->phone {stats['up']} B, phone->HU {stats['down']} B")


if __name__ == "__main__":
    main()
