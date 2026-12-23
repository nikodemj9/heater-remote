#!/usr/bin/env python3
"""Local controller for the Philips CX3120 heater. No internet, no cloud, no extra packages.

    python heater.py              start the controller and open the page
    python heater.py --check      find the heater, print its readings, change nothing
    python heater.py --install    (Termux) start automatically whenever Termux is opened
    python heater.py --host IP    skip the search and use this address

Protocol and field meanings come from these projects (Apache-2.0 / MIT):
    https://github.com/tinkerologie/philips-airctrl
    https://github.com/tinkerologie/ha-philips-airpurifier
    https://github.com/mrverrall/philips-heater-coap
"""

import argparse
import hashlib
import json
import os
import queue
import re
import shutil
import socket
import struct
import subprocess
import sys
import threading
import time
import webbrowser
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

COAP_PORT = 5683
WEB_PORT = 8765
CONFIG = os.path.join(os.path.expanduser("~"), ".philips-heater.json")

POWER, MODE_A, MODE_B = "D03102", "D0310A", "D0310C"
TARGET, ROOM, OSC = "D0310E", "D03224", "D0320F"
HEATING, MODEL, FIRMWARE = "D0313F", "D01S05", "D01S12"
TICKLE = "D03182"  # does nothing on the heater except make it send its status
MIN_TARGET, MAX_TARGET = 1, 37

MODES = {
    "off": {POWER: 0},
    "auto": {POWER: 1, MODE_A: 3, MODE_B: 0},
    "low": {POWER: 1, MODE_A: 3, MODE_B: 66},
    "medium": {POWER: 1, MODE_A: 3, MODE_B: 67},
    "high": {POWER: 1, MODE_A: 3, MODE_B: 65},
    "fan": {POWER: 1, MODE_A: 1, MODE_B: -127},
}
MODE_NAMES = {0: "auto", 65: "high", 66: "low", 67: "medium", -127: "fan"}
HEATING_NAMES = {0: "not heating", -16: "target reached", 65: "heating, high",
                 66: "heating, low", 67: "heating, medium"}


# --------------------------------------------------------------------------- AES-128-CBC

def _build_tables():
    sbox, p, q = [0] * 256, 1, 1
    while True:
        p = (p ^ (p << 1) ^ (0x1B if p & 0x80 else 0)) & 0xFF
        q ^= q << 1
        q ^= q << 2
        q ^= q << 4
        q &= 0xFF
        if q & 0x80:
            q ^= 0x09
        x = q
        for shift in (1, 2, 3, 4):
            x ^= ((q << shift) | (q >> (8 - shift))) & 0xFF
        sbox[p] = x ^ 0x63
        if p == 1:
            break
    sbox[0] = 0x63
    inverse = [0] * 256
    for i, value in enumerate(sbox):
        inverse[value] = i
    return sbox, inverse


SBOX, INV_SBOX = _build_tables()


def _gmul(a, b):
    result = 0
    while b:
        if b & 1:
            result ^= a
        a = ((a << 1) ^ (0x11B if a & 0x80 else 0)) & 0xFF
        b >>= 1
    return result


MUL = {n: [_gmul(i, n) for i in range(256)] for n in (2, 3, 9, 11, 13, 14)}


def _round_keys(key):
    words = [list(key[i:i + 4]) for i in range(0, 16, 4)]
    rcon = 1
    for i in range(4, 44):
        word = list(words[i - 1])
        if i % 4 == 0:
            word = [SBOX[b] for b in word[1:] + word[:1]]
            word[0] ^= rcon
            rcon = _gmul(rcon, 2)
        words.append([a ^ b for a, b in zip(words[i - 4], word)])
    return [sum(words[i:i + 4], []) for i in range(0, 44, 4)]


def _encrypt_block(block, keys):
    s = [a ^ b for a, b in zip(block, keys[0])]
    for rnd in range(1, 11):
        s = [SBOX[s[(i + 4 * (i % 4)) % 16]] for i in range(16)]
        if rnd < 10:
            out = []
            for c in range(0, 16, 4):
                a, b, d, e = s[c:c + 4]
                out += [MUL[2][a] ^ MUL[3][b] ^ d ^ e, a ^ MUL[2][b] ^ MUL[3][d] ^ e,
                        a ^ b ^ MUL[2][d] ^ MUL[3][e], MUL[3][a] ^ b ^ d ^ MUL[2][e]]
            s = out
        s = [a ^ b for a, b in zip(s, keys[rnd])]
    return bytes(s)


def _decrypt_block(block, keys):
    s = [a ^ b for a, b in zip(block, keys[10])]
    for rnd in range(9, -1, -1):
        s = [INV_SBOX[s[(i - 4 * (i % 4)) % 16]] for i in range(16)]
        s = [a ^ b for a, b in zip(s, keys[rnd])]
        if rnd:
            out = []
            for c in range(0, 16, 4):
                a, b, d, e = s[c:c + 4]
                out += [MUL[14][a] ^ MUL[11][b] ^ MUL[13][d] ^ MUL[9][e],
                        MUL[9][a] ^ MUL[14][b] ^ MUL[11][d] ^ MUL[13][e],
                        MUL[13][a] ^ MUL[9][b] ^ MUL[14][d] ^ MUL[11][e],
                        MUL[11][a] ^ MUL[13][b] ^ MUL[9][d] ^ MUL[14][e]]
            s = out
    return bytes(s)


def _key_iv(counter):
    digest = hashlib.md5(("JiangPan" + counter).encode()).hexdigest().upper().encode()
    return _round_keys(digest[:16]), digest[16:]


def encrypt(counter, text):
    keys, previous = _key_iv(counter)
    data = text.encode()
    padding = 16 - len(data) % 16
    data += bytes([padding]) * padding
    out = b""
    for i in range(0, len(data), 16):
        previous = _encrypt_block(bytes(a ^ b for a, b in zip(data[i:i + 16], previous)), keys)
        out += previous
    body = counter + out.hex().upper()
    return body + hashlib.sha256(body.encode()).hexdigest().upper()


def decrypt(message):
    body, digest = message[:-64], message[-64:]
    if len(body) < 40 or hashlib.sha256(body.encode()).hexdigest().upper() != digest:
        raise ValueError("damaged status message")
    keys, previous = _key_iv(body[:8])
    data, out = bytes.fromhex(body[8:]), b""
    for i in range(0, len(data), 16):
        block = data[i:i + 16]
        out += bytes(a ^ b for a, b in zip(_decrypt_block(block, keys), previous))
        previous = block
    return out[:-out[-1]].decode()


# --------------------------------------------------------------------------- CoAP messages

GET, POST = 1, 2
CON, NON, ACK, RST = 0, 1, 2, 3
OPT_OBSERVE, OPT_PATH, OPT_BLOCK2 = 6, 11, 23


def _uint(value):
    return value.to_bytes((value.bit_length() + 7) // 8, "big")


def _extended(value):
    if value < 13:
        return value, b""
    if value < 269:
        return 13, bytes([value - 13])
    return 14, struct.pack("!H", value - 269)


def coap_encode(kind, code, mid, token=b"", options=(), payload=b""):
    out = bytes([0x40 | kind << 4 | len(token), code]) + struct.pack("!H", mid) + token
    previous = 0
    for number, value in sorted(options, key=lambda o: o[0]):
        delta, delta_ext = _extended(number - previous)
        length, length_ext = _extended(len(value))
        out += bytes([delta << 4 | length]) + delta_ext + length_ext + value
        previous = number
    return out + (b"\xff" + payload if payload else b"")


def coap_decode(data):
    if len(data) < 4 or data[0] >> 6 != 1:
        raise ValueError("not CoAP")
    token_len = data[0] & 15
    message = {"kind": data[0] >> 4 & 3, "code": data[1], "mid": data[2] << 8 | data[3],
               "token": data[4:4 + token_len], "options": {}, "payload": b""}
    pos, number = 4 + token_len, 0

    def extended(nibble, pos):
        if nibble == 13:
            return data[pos] + 13, pos + 1
        if nibble == 14:
            return (data[pos] << 8 | data[pos + 1]) + 269, pos + 2
        if nibble == 15:
            raise ValueError("bad option")
        return nibble, pos

    try:
        while pos < len(data):
            if data[pos] == 0xFF:
                message["payload"] = data[pos + 1:]
                break
            head = data[pos]
            delta, pos = extended(head >> 4, pos + 1)
            length, pos = extended(head & 15, pos)
            number += delta
            message["options"][number] = data[pos:pos + length]
            pos += length
    except IndexError:
        raise ValueError("truncated CoAP") from None
    return message


def path_options(path):
    return [(OPT_PATH, part.encode()) for part in path.strip("/").split("/")]


def new_socket():
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_RCVBUF, 1 << 18)
    sock.bind(("0.0.0.0", 0))
    return sock


# --------------------------------------------------------------------------- finding the heater

def local_addresses():
    """IPv4 addresses of this device. Includes the hotspot interface on Android."""
    found = []
    try:
        import array
        import fcntl
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            buf = array.array("B", bytes(40 * 64))
            address, _ = buf.buffer_info()
            size, _ = struct.unpack("iP", fcntl.ioctl(
                sock.fileno(), 0x8912, struct.pack("iP", len(buf), address)))  # SIOCGIFCONF
            raw, step = buf.tobytes()[:size], 40 if struct.calcsize("P") == 8 else 32
            for i in range(0, size, step):
                name = raw[i:i + 16].split(b"\0")[0].decode()
                found.append((name, socket.inet_ntoa(raw[i + 20:i + 24])))
    except (ImportError, OSError):
        pass
    if not found:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as sock:
            try:
                sock.connect(("192.168.255.255", 9))
                found.append(("", sock.getsockname()[0]))
            except OSError:
                pass
        try:
            found += [("", ip) for ip in socket.gethostbyname_ex(socket.gethostname())[2]]
        except OSError:
            pass
    skip = ("lo", "rmnet", "ccmni", "pdp", "wwan", "tun", "ppp", "v4-", "clat", "dummy")
    private = re.compile(r"(192\.168|10\.\d+|172\.(1[6-9]|2\d|3[01]))\.")
    return list(dict.fromkeys(ip for name, ip in found
                              if private.match(ip) and not name.startswith(skip)))


def discover(first=None, addresses=None):
    """Ask every address on the local networks whether it is a Philips heater."""
    targets = [first] if first else []
    for own in local_addresses() if addresses is None else addresses:
        prefix = own.rsplit(".", 1)[0]
        targets += [f"{prefix}.{n}" for n in range(1, 255) if f"{prefix}.{n}" != own]
    targets = list(dict.fromkeys(targets))
    # Identity first. Some firmware may not answer that, so then try the handshake.
    for path, code in (("/sys/dev/info", GET), ("/sys/dev/info", GET), ("/sys/dev/sync", POST)):
        with new_socket() as sock:
            for n, ip in enumerate(targets):
                payload = os.urandom(4).hex().upper().encode() if code == POST else b""
                packet = coap_encode(NON, code, n + 1, os.urandom(4), path_options(path), payload)
                try:
                    sock.sendto(packet, (ip, COAP_PORT))
                except OSError:
                    pass
                if n % 32 == 31:
                    time.sleep(0.02)
            deadline = time.monotonic() + 2.5
            while (left := deadline - time.monotonic()) > 0:
                sock.settimeout(left)
                try:
                    data, (ip, _) = sock.recvfrom(65535)
                    text = coap_decode(data)["payload"].decode()
                    if code == POST:
                        if re.fullmatch(r"[0-9A-Fa-f]{8}", text):
                            return ip
                    elif str(json.loads(text).get("modelid", "")).upper().startswith("CX3"):
                        return ip
                except socket.timeout:
                    break
                except (OSError, ValueError, AttributeError):
                    continue
    return None


# --------------------------------------------------------------------------- the heater

class Offline(Exception):
    pass


class Heater:
    FIRST_STATUS_WAIT = 3
    IDLE_LIMIT = 45

    def __init__(self, host=None, port=COAP_PORT, fixed=False):
        self.host, self.port, self.fixed = host, port, fixed
        self.status, self.updated, self.connected = {}, 0.0, False
        self.message = "Starting"
        self.commands = queue.Queue()
        self.sock = None
        self.counter = 0
        self.mid = int.from_bytes(os.urandom(2), "big")
        self.status_tokens = []
        self.replies = {}
        self.blocks = {}
        self.tickle_value = 0

    # -- talking to the device

    def _send(self, code, path, payload=b"", options=(), token=None):
        token = token or os.urandom(4)
        self.mid = (self.mid + 1) & 0xFFFF
        packet = coap_encode(NON, code, self.mid, token,
                             path_options(path) + list(options), payload)
        try:
            self.sock.sendto(packet, (self.host, self.port))
        except OSError as err:
            raise Offline(f"cannot send to {self.host}: {err}") from None
        return token

    def _pump(self, timeout):
        """Receive at most one message and file it."""
        self.sock.settimeout(max(timeout, 0.01))
        try:
            data, source = self.sock.recvfrom(65535)
            message = coap_decode(data)
        except (OSError, ValueError):
            return
        if source[0] != self.host:
            return
        token = message["token"]
        known = token in self.status_tokens or token in self.replies or token in self.blocks
        if message["kind"] == CON:
            self.sock.sendto(coap_encode(ACK if known else RST, 0, message["mid"]), source)
        elif not known and message["code"] and message["kind"] == NON:
            self.sock.sendto(coap_encode(RST, 0, message["mid"]), source)
        if token in self.replies:
            self.replies[token] = message
        elif token in self.status_tokens or token in self.blocks:
            self._collect_status(token, message)

    def _collect_status(self, token, message):
        payload = self.blocks.pop(token, b"") + message["payload"]
        block = int.from_bytes(message["options"].get(OPT_BLOCK2, b""), "big")
        if block & 8:  # long status split into parts: ask for the next one
            following = os.urandom(4)
            self.blocks = {following: payload}
            option = (OPT_BLOCK2, _uint(((block >> 4) + 1) << 4 | block & 7))
            self._send(GET, "/sys/dev/status", options=[option], token=following)
            return
        try:
            reported = json.loads(decrypt(payload.decode()))["state"]["reported"]
        except (ValueError, KeyError, TypeError, IndexError):
            return
        self.status.update(reported)  # replies to commands carry only some of the fields
        self.updated = time.monotonic()
        self.connected = True
        self.message = "Connected"

    def _ask(self, code, path, payload, timeout):
        token = self._send(code, path, payload)
        self.replies[token] = None
        try:
            deadline = time.monotonic() + timeout
            while self.replies[token] is None and time.monotonic() < deadline:
                self._pump(min(0.25, deadline - time.monotonic()))
            return self.replies[token]
        finally:
            del self.replies[token]

    def _sync(self):
        for _ in range(4):
            reply = self._ask(POST, "/sys/dev/sync", os.urandom(4).hex().upper().encode(), 2)
            text = reply["payload"].decode(errors="replace") if reply else ""
            if re.fullmatch(r"[0-9A-Fa-f]{8}", text):
                self.counter = int(text, 16)
                return
        raise Offline("the heater does not answer")

    def _observe(self):
        self.status_tokens = self.status_tokens[-3:]
        self.status_tokens.append(self._send(GET, "/sys/dev/status", options=[(OPT_OBSERVE, b"")]))

    def _write(self, values, attempts=3):
        desired = {"CommandType": "app", "DeviceId": "", "EnduserId": "", **values}
        text = json.dumps({"state": {"desired": desired}})
        for _ in range(attempts):
            self.counter = (self.counter + 1) & 0xFFFFFFFF
            reply = self._ask(POST, "/sys/dev/control",
                              encrypt(f"{self.counter:08X}", text).encode(), 3)
            try:
                if reply and json.loads(reply["payload"]).get("status") == "success":
                    return True
            except (ValueError, AttributeError):
                pass
            self._sync()
        return False

    def _tickle(self):
        """Some firmware only sends its status when something is written."""
        self._observe()
        self._pump(0.3)
        self.tickle_value ^= 1
        self._write({TICKLE: self.tickle_value}, attempts=1)

    def _wait_status(self, timeout):
        before, deadline = self.updated, time.monotonic() + timeout
        while self.updated == before and time.monotonic() < deadline:
            self._pump(0.25)
        return self.updated != before

    def _refresh(self):
        self._observe()
        if self._wait_status(self.FIRST_STATUS_WAIT):
            return
        for _ in range(3):
            self._tickle()
            if self._wait_status(self.FIRST_STATUS_WAIT):
                self._observe()  # a write ends the previous subscription
                return
        raise Offline("the heater is found but sends no readings")

    def connect(self):
        if not self.fixed:
            self.message = "Looking for the heater"
            found = discover(self.host)
            if not found:
                raise Offline("Heater not found. Is the hotspot on and the heater plugged in?")
            self.host = found
        self.close()
        self.sock = new_socket()
        self.message = f"Connecting to {self.host}"
        self._sync()
        self._refresh()

    def close(self):
        if self.sock:
            self.sock.close()
        self.sock, self.status_tokens, self.replies, self.blocks = None, [], {}, {}

    # -- background loop

    def _run_command(self, values, done, outcome):
        try:
            model = str(self.status.get(MODEL, ""))
            if model and not model.upper().startswith("CX3"):
                outcome["error"] = f"This is a {model}, not a CX3120. Nothing was changed."
                return
            self._observe()
            self._pump(0.2)
            if not self._write(values):
                outcome["error"] = "The heater did not accept the command."
                return
            self._refresh()
            wrong = [k for k, v in values.items() if k in self.status and self.status[k] != v]
            if wrong:  # the first reading can predate the change
                self._wait_status(2)
                wrong = [k for k in wrong if self.status[k] != values[k]]
            if wrong:
                outcome["error"] = "The heater confirmed the command but reports a different value."
        except Offline as err:
            outcome["error"] = f"Command not confirmed: {err}"
            raise
        finally:
            done.set()

    def run(self):
        delay = 2
        while True:
            try:
                self.connect()
                save_host(self.host)
                delay = 2
                while True:
                    try:
                        self._run_command(*self.commands.get_nowait())
                    except queue.Empty:
                        self._pump(0.25)
                    if time.monotonic() - self.updated > self.IDLE_LIMIT:
                        self._refresh()
            except Offline as err:
                self.message = str(err)
            except OSError as err:
                self.message = f"Network problem: {err}"
            self.connected = False
            self.close()
            while not self.commands.empty():
                _, done, outcome = self.commands.get()
                outcome["error"] = "The heater is not connected."
                done.set()
            time.sleep(delay)
            delay = min(delay * 2, 15)

    # -- used by the web page

    def command(self, values):
        if not self.connected:
            return "The heater is not connected."
        done, outcome = threading.Event(), {}
        self.commands.put((values, done, outcome))
        if not done.wait(40):
            return "The heater is not responding."
        return outcome.get("error")

    def view(self):
        s = dict(self.status)
        room = s.get(ROOM)
        on = s.get(POWER) == 1
        return {
            "connected": self.connected,
            "message": self.message,
            "host": self.host,
            "room": room / 10 if isinstance(room, (int, float)) else None,
            "target": s.get(TARGET),
            "mode": (MODE_NAMES.get(s.get(MODE_B)) if on else "off") if POWER in s else None,
            "heating": HEATING_NAMES.get(s.get(HEATING)) if on else None,
            "swing": bool(s.get(OSC)),
            "age": round(time.monotonic() - self.updated) if self.updated else None,
            "model": s.get(MODEL),
            "firmware": s.get(FIRMWARE),
        }


def save_host(host):
    try:
        with open(CONFIG, "w") as f:
            json.dump({"host": host}, f)
    except OSError:
        pass


def load_host():
    try:
        with open(CONFIG) as f:
            return json.load(f).get("host")
    except (OSError, ValueError, AttributeError):
        return None


# --------------------------------------------------------------------------- web page

PAGE = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Heater</title>
<style>
:root{--bg:#f4f1ec;--card:#fff;--ink:#26221d;--dim:#746b60;--line:#ddd5ca;--hot:#b8430f;--on:#fff}
@media(prefers-color-scheme:dark){:root{--bg:#191613;--card:#25211c;--ink:#f2ece4;--dim:#a79d90;--line:#3c352d;--hot:#ff8a4c;--on:#201208}}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--ink);font:17px/1.4 system-ui,sans-serif}
main{max-width:430px;margin:0 auto;padding:20px 16px 32px}
#status{color:var(--dim);font-size:15px;min-height:42px}
section{background:var(--card);border:1px solid var(--line);border-radius:16px;padding:18px;margin-top:14px}
h2{font-size:15px;font-weight:600;color:var(--dim);margin:0}
#room{font-size:76px;font-weight:300;line-height:1.1;font-variant-numeric:tabular-nums}
#heating{color:var(--dim)}#heating.active{color:var(--hot);font-weight:600}
.step{display:flex;align-items:center;justify-content:space-between;margin-top:8px}
.step output{font-size:44px;font-variant-numeric:tabular-nums}
button{font:inherit;color:var(--ink);background:transparent;border:1px solid var(--line);border-radius:12px;min-height:52px;cursor:pointer}
button:focus-visible{outline:3px solid var(--hot);outline-offset:2px}
button[aria-pressed=true]{background:var(--hot);border-color:var(--hot);color:var(--on);font-weight:600}
button:disabled{opacity:.4;cursor:default}
.step button{width:68px;height:60px;font-size:30px;line-height:1}
.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:8px;margin-top:10px}
#swing{width:100%}
#hint{color:var(--dim);font-size:15px;margin:10px 0 0}
#error{color:var(--hot);font-weight:600;margin:14px 2px 0;min-height:24px}
</style></head><body><main>
<div id="status" role="status">Starting</div>
<section><h2>Room temperature</h2><div id="room">--</div><div id="heating">&nbsp;</div></section>
<section><h2>Auto temperature</h2>
<div class="step"><button id="down" aria-label="Lower">&minus;</button><output id="target">--</output><button id="up" aria-label="Raise">+</button></div>
<p id="hint">&nbsp;</p></section>
<section><h2>Mode</h2><div class="grid" id="modes"></div></section>
<section><button id="swing">Swing</button></section>
<p id="error" role="alert"></p>
</main><script>
const $=id=>document.getElementById(id);
let state={},wanted=null,timer=null,busy=false,line=Promise.resolve();
for(const m of ["auto","low","medium","high","fan","off"]){
  const b=document.createElement("button");b.textContent=m[0].toUpperCase()+m.slice(1);b.dataset.mode=m;
  b.onclick=()=>send({mode:m});$("modes").append(b)}
function draw(){
  const s=state,ok=s.connected&&!busy;
  $("status").textContent=busy?"Sending to the heater":s.connected?`${s.model||"Heater"} connected, updated ${s.age} s ago`:(s.message||"Not connected");
  $("room").textContent=s.room==null?"--":s.room.toFixed(1)+"\\u00b0";
  $("room").style.opacity=s.connected?1:.4;
  $("heating").textContent=s.connected&&s.heating?s.heating[0].toUpperCase()+s.heating.slice(1):"\\u00a0";
  $("heating").className=s.connected&&(s.heating||"").startsWith("heating")?"active":"";
  const t=wanted??s.target;$("target").textContent=t==null?"--":t+"\\u00b0";
  $("hint").textContent=s.connected&&s.mode&&s.mode!="auto"?"Used only in Auto mode. Choose Auto below.":"\\u00a0";
  $("down").disabled=!ok||t==null||t<=MIN;$("up").disabled=!ok||t==null||t>=MAX;
  for(const b of $("modes").children){b.disabled=!ok;b.setAttribute("aria-pressed",s.connected&&s.mode==b.dataset.mode)}
  $("swing").disabled=!ok;$("swing").setAttribute("aria-pressed",!!(s.connected&&s.swing))}
// One request at a time, so a quick tap on a mode cannot overtake a temperature change.
function send(body){return line=line.then(()=>deliver(body))}
async function deliver(body){
  busy=true;$("error").textContent="";draw();
  try{const r=await fetch("/api/set",{method:"POST",headers:{"Content-Type":"application/json"},body:JSON.stringify(body)});
    const j=await r.json();state=j.state||state;$("error").textContent=j.error||""}
  catch{$("error").textContent="The controller is not running. Open Termux again."}
  busy=false;if("target" in body)wanted=null;draw()}
function step(d){wanted=Math.min(MAX,Math.max(MIN,(wanted??state.target)+d));draw();
  const target=wanted;clearTimeout(timer);timer=setTimeout(()=>send({target}),900)}
$("down").onclick=()=>step(-1);$("up").onclick=()=>step(1);
$("swing").onclick=()=>send({swing:!state.swing});
async function poll(){
  if(!busy)try{const s=await(await fetch("/api/state")).json();if(!busy)state=s}
  catch{state={...state,connected:false,message:"The controller is not running. Open Termux again."}}
  draw()}
setInterval(poll,2000);poll();
</script></body></html>
""".replace("MIN", str(MIN_TARGET)).replace("MAX", str(MAX_TARGET))


def parse_request(body):
    """Turn a request from the page into heater fields, or raise ValueError."""
    if not isinstance(body, dict) or len(body) != 1:
        raise ValueError("bad request")
    (name, value), = body.items()
    if name == "mode" and isinstance(value, str) and value in MODES:
        return MODES[value]
    if name == "target" and type(value) is int and MIN_TARGET <= value <= MAX_TARGET:
        return {TARGET: value}
    if name == "swing" and isinstance(value, bool):
        return {OSC: 45 if value else 0}
    raise ValueError("bad request")


def make_handler(heater, port):
    allowed = {f"127.0.0.1:{port}", f"localhost:{port}"}

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def reply(self, code, data, kind="application/json"):
            body = data.encode() if isinstance(data, str) else json.dumps(data).encode()
            self.send_response(code)
            self.send_header("Content-Type", f"{kind}; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            if self.headers.get("Host") not in allowed:
                self.reply(403, {"error": "forbidden"})
            elif self.path == "/":
                self.reply(200, PAGE, "text/html")
            elif self.path == "/api/state":
                self.reply(200, heater.view())
            elif self.path == "/api/raw":
                self.reply(200, heater.status)
            else:
                self.reply(404, {"error": "not found"})

        def do_POST(self):
            # The Host and JSON checks stop other web pages from controlling the heater.
            if (self.headers.get("Host") not in allowed or self.path != "/api/set"
                    or self.headers.get("Content-Type") != "application/json"):
                self.reply(403, {"error": "forbidden"})
                return
            try:
                length = min(int(self.headers.get("Content-Length", 0)), 1000)
                values = parse_request(json.loads(self.rfile.read(length)))
            except ValueError:
                self.reply(400, {"error": "bad request"})
                return
            error = heater.command(values)
            self.reply(200, {"error": error, "state": heater.view()})

    return Handler


class WebServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = os.name != "nt"


# --------------------------------------------------------------------------- command line

def open_page(url):
    if shutil.which("termux-open-url"):
        subprocess.run(["termux-open-url", url], check=False)
    else:
        webbrowser.open(url)


def install():
    marker = "# philips heater"
    rc = os.path.join(os.path.expanduser("~"), ".bashrc")
    existing = ""
    if os.path.exists(rc):
        with open(rc) as f:
            existing = f.read()
    if marker in existing:
        print("Already installed.")
        return
    with open(rc, "a") as f:
        f.write(f'\npython "{os.path.abspath(__file__)}" {marker}\n')
    print("Done. From now on, opening Termux starts the heater controller.")
    print(f"To undo, delete the last line of {rc}")


def check(heater):
    print("This device's addresses:", ", ".join(local_addresses()) or "none found")
    try:
        heater.connect()
    except Offline as err:
        print("FAILED:", err)
        return 1
    heater._wait_status(1)
    v = heater.view()
    print(f"Found {v['model'] or 'heater'} at {v['host']}, firmware {v['firmware']}")
    print(f"Room temperature: {v['room']} C")
    print(f"Auto temperature: {v['target']} C")
    print(f"Mode: {v['mode']}, swing: {'on' if v['swing'] else 'off'}")
    print("Local control is available on this heater.")
    return 0


def main():
    parser = argparse.ArgumentParser(description="Local controller for the Philips CX3120")
    parser.add_argument("--host", help="heater address, if the search does not find it")
    parser.add_argument("--check", action="store_true", help="print readings and exit")
    parser.add_argument("--install", action="store_true", help="start when Termux opens")
    parser.add_argument("--port", type=int, default=WEB_PORT, help=argparse.SUPPRESS)
    parser.add_argument("--no-open", action="store_true", help="do not open the page")
    args = parser.parse_args()

    if args.install:
        install()
        return 0
    heater = Heater(args.host or load_host(), fixed=bool(args.host))
    if args.check:
        return check(heater)

    url = f"http://127.0.0.1:{args.port}/"
    try:
        server = WebServer(("127.0.0.1", args.port), make_handler(heater, args.port))
    except OSError:
        print("The controller is already running:", url)
        if not args.no_open:
            open_page(url)
        return 0
    if shutil.which("termux-wake-lock"):
        subprocess.run(["termux-wake-lock"], check=False)
    threading.Thread(target=heater.run, daemon=True).start()
    print("Heater controller:", url)
    print("Keep this running in the background. Press Ctrl+C to stop.")
    if not args.no_open:
        open_page(url)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        if shutil.which("termux-wake-unlock"):
            subprocess.run(["termux-wake-unlock"], check=False)
    return 0


if __name__ == "__main__":
    sys.exit(main())
