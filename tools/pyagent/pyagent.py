#!/usr/bin/env python3
"""pyagent - independent minimal Beszel agent (WebSocket mode) written from docs/PROTOCOL.md.

It exists to (a) prove the spec is sufficient to implement an agent without reading Go,
(b) log the REAL hub's requests byte-for-byte (golden vectors) and (c) run timing experiments
against the real hub.  Needs: pip install websockets cbor2 cryptography

  pyagent.py --hub-url http://127.0.0.1:8090 --token TOKEN --key "ssh-ed25519 AAAA..." \
             [--name NAME] [--state-dir DIR] [--session SECS] [--log FILE.jsonl] [--unsupported error|silent]
"""
import argparse
import asyncio
import base64
import binascii
import json
import os
import secrets
import socket
import sys
import time
import urllib.parse

import cbor2
import websockets
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PublicKey

VERSION = "0.21.2"
GET_DATA, CHECK_FINGERPRINT, GET_CONTAINER_LOGS, GET_CONTAINER_INFO, GET_SMART_DATA, GET_SYSTEMD_INFO, \
    GET_ZFS_DATA, SYNC_NETWORK_MONITORS, GET_PACKAGE_UPDATES, GET_SYSTEMD_LOGS = range(10)
ACTION_NAMES = ["GetData", "CheckFingerprint", "GetContainerLogs", "GetContainerInfo", "GetSmartData",
                "GetSystemdInfo", "GetZfsData", "SyncNetworkMonitors", "GetPackageUpdates", "GetSystemdLogs"]


def parse_ssh_ed25519(line: str) -> Ed25519PublicKey:
    parts = line.split()
    blob = base64.b64decode(parts[1])
    # ssh wire format: string "ssh-ed25519", string <32 bytes>
    n = int.from_bytes(blob[0:4], "big")
    kt = blob[4:4 + n]
    assert kt == b"ssh-ed25519", kt
    off = 4 + n
    m = int.from_bytes(blob[off:off + 4], "big")
    raw = blob[off + 4:off + 4 + m]
    return Ed25519PublicKey.from_public_bytes(raw)


def hexs(b: bytes) -> str:
    return binascii.hexlify(b).decode()


class Agent:
    def __init__(self, a):
        self.a = a
        self.pub = parse_ssh_ed25519(a.key)
        os.makedirs(a.state_dir, exist_ok=True)
        fpf = os.path.join(a.state_dir, "fingerprint")
        if a.fingerprint:
            self.fp = a.fingerprint
        elif os.path.exists(fpf):
            self.fp = open(fpf).read().strip()
        else:
            self.fp = secrets.token_hex(24)  # 48 hex chars, like sha256[:24]
            open(fpf, "w").write(self.fp)
        self.t0 = time.time()
        self.logf = open(a.log, "a") if a.log else None
        self.verified = False

    def log(self, direction, kind, data=None, **extra):
        rec = {"t": round(time.time() - self.t0, 3), "ts": round(time.time(), 3), "dir": direction, "kind": kind}
        if data is not None:
            rec["len"] = len(data)
            rec["hex"] = hexs(data)
        rec.update(extra)
        line = json.dumps(rec)
        if self.logf:
            self.logf.write(line + "\n")
            self.logf.flush()
        print("%7.3f %-10s %-10s %s" % (rec["t"], direction, kind, json.dumps(extra)[:160]), flush=True)

    # ---- payloads -------------------------------------------------------
    def combined(self, include_details: bool) -> dict:
        la = [0.1, 0.2, 0.3]
        cd = {
            0: {  # Stats
                0: 12.5, 2: 4.0, 3: 1.5, 4: 37.5, 5: 0.5, 9: 100.0, 10: 40.0, 11: 40.0,
                26: [1000, 2000], 28: la, 29: [80, 4], 32: [0, 0],
                33: [5.0, 5.0, 0.0, 0.0, 80.0, 0.0, 0.0, 10.0],
                41: [4 * 2 ** 30, int(1.5 * 2 ** 30), 2 ** 29, 0], 42: [0, 0],
            },
            1: {  # Info
                3: 8, 5: 12345, 6: 12.5, 7: 37.5, 8: 40.0, 9: 0.0, 10: VERSION, 18: 3000, 19: la,
                20: 2, 23: [80, 4],
            },
            2: None,  # containers
            6: {},  # monitors
        }
        if self.a.payload == "minimal":
            cd = {0: {0: 12.5, 4: 37.5, 11: 40.0}, 1: {5: 1, 6: 12.5, 7: 37.5, 8: 40.0, 10: VERSION}}
        elif self.a.payload == "ints":  # CBOR ints where Go expects float64
            cd[0].update({0: 12, 4: 37, 11: 40, 9: 100, 10: 40})
            cd[1].update({6: 12, 7: 37, 8: 40})
        if self.a.payload == "nodetails":
            include_details = False
        if include_details:
            cd[4] = {0: self.a.name or socket.gethostname(), 1: "5.15.0-android", 2: 8, 3: 8, 4: "Snapdragon (test)",
                     5: 0, 6: "Android 14 (pyagent)", 7: "aarch64", 9: 4 * 2 ** 30}
        return cd

    def fingerprint_response(self, need_sys_info: bool) -> dict:
        fr = {0: self.fp}
        if need_sys_info:
            fr[1] = self.a.name or socket.gethostname()
            fr[2] = str(self.a.port)
            if self.a.name:
                fr[3] = self.a.name
        return fr

    # ---- main loop ------------------------------------------------------
    async def run(self):
        u = urllib.parse.urlparse(self.a.hub_url)
        scheme = "wss" if u.scheme == "https" else "ws"
        url = urllib.parse.urlunparse((scheme, u.netloc, (u.path.rstrip("/") + "/api/beszel/agent-connect"), "", "", ""))
        headers = {"X-Token": self.a.token, "X-Beszel": self.a.version,
                   "User-Agent": "Mozilla/5.0 (Macintosh; Intel Mac OS X 14_0_0) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"}
        self.t0 = time.time()
        self.log("agent", "connecting", url=url)
        async with websockets.connect(url, additional_headers=headers, ping_interval=None, compression=None,
                                      max_size=None) as ws:
            self.log("agent", "connected", status=101)
            try:
                if self.a.session:
                    await asyncio.wait_for(self.loop(ws), timeout=self.a.session)
                    self.log("hub", "socket-ended", code=ws.close_code, reason=ws.close_reason)
                else:
                    await self.loop(ws)
                self.log("hub", "socket-ended", code=ws.close_code, reason=ws.close_reason)
            except asyncio.TimeoutError:
                self.log("agent", "session-timeout", secs=self.a.session)
                await ws.close(1000)
            except websockets.ConnectionClosed as e:
                self.log("hub", "closed", code=e.rcvd.code if e.rcvd else None, reason=e.rcvd.reason if e.rcvd else None)

    async def loop(self, ws):
        async for msg in ws:
            if isinstance(msg, str):
                self.log("hub->agent", "text", msg.encode())
                continue
            try:
                req = cbor2.loads(msg)
            except Exception as e:  # noqa
                self.log("hub->agent", "bad-cbor", msg, err=str(e))
                continue
            action = req.get(0, 0)
            rid = req.get(2)
            data = req.get(1)
            self.log("hub->agent", ACTION_NAMES[action] if action < len(ACTION_NAMES) else "action%d" % action, msg,
                     id=rid, payload=repr(data)[:100])
            if action == CHECK_FINGERPRINT:
                try:
                    self.pub.verify(data[0], self.a.token.encode())
                except InvalidSignature:
                    self.log("agent", "BAD-SIGNATURE-closing")
                    await ws.close(1000)
                    return
                self.verified = True
                await self.reply(ws, {0: rid, 2: self.fingerprint_response(bool(data.get(1)))})
            elif not self.verified:
                self.log("agent", "ignored-unverified")
            elif action == GET_DATA:
                opts = data or {}
                if self.a.data_key == 7:  # generic Data field: raw CBOR (not a byte string) embedded under key 7
                    raw = cbor2.dumps(0) + cbor2.dumps(rid) + cbor2.dumps(7) + cbor2.dumps(self.combined(bool(opts.get(1))))
                    b = b"\xa2" + raw
                    self.log("agent->hub", "response", b, id=rid, key=7)
                    await ws.send(b)
                else:
                    await self.reply(ws, {0: rid, 1: self.combined(bool(opts.get(1)))})
            elif action == GET_SMART_DATA:
                await self.reply(ws, {0: rid, 5: {}})  # empty SMART map
            elif action == SYNC_NETWORK_MONITORS:
                await self.reply(ws, {0: rid, 7: {}})
            elif action == GET_ZFS_DATA:
                await self.reply(ws, {0: rid, 7: {}})
            elif action == GET_PACKAGE_UPDATES:
                await self.reply(ws, {0: rid, 7: {}})
            else:
                if self.a.unsupported == "error":
                    await self.reply(ws, {0: rid, 3: "unsupported action"})
                else:
                    self.log("agent", "unsupported-silent")

    async def reply(self, ws, obj):
        if self.a.payload == "badutf8" and 1 in obj:
            obj = dict(obj); obj[1] = dict(obj[1]); obj[1][4] = {0: "HOSTNAMEBAD", 1: "k", 2: 1, 3: 1, 4: "c", 5: 0, 6: "o", 7: "a", 9: 1}
            b = cbor2.dumps(obj).replace(b"HOSTNAMEBAD", b"HOSTNAME\xff\xfe\xfd")
        else:
            b = cbor2.dumps(obj, canonical=self.a.payload == "canonical")
        self.log("agent->hub", "response", b, id=obj.get(0))
        await ws.send(b)


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--hub-url", required=True)
    p.add_argument("--token", required=True)
    p.add_argument("--key", required=True, help="hub public key (authorized_keys line)")
    p.add_argument("--name", default="")
    p.add_argument("--port", default="45876")
    p.add_argument("--version", default=VERSION, help="value of X-Beszel header")
    p.add_argument("--fingerprint", default="")
    p.add_argument("--state-dir", default=os.path.expanduser("~/.pyagent"))
    p.add_argument("--session", type=float, default=0, help="close the socket after N seconds (SLEEPY emulation)")
    p.add_argument("--log", default="")
    p.add_argument("--payload", default="full", choices=["full", "minimal", "ints", "nodetails", "badutf8", "canonical"])
    p.add_argument("--data-key", type=int, choices=[1, 7], default=1, help="AgentResponse key carrying CombinedData for GetData")
    p.add_argument("--unsupported", choices=["error", "silent"], default="error")
    a = p.parse_args()
    asyncio.run(Agent(a).run())


if __name__ == "__main__":
    main()
