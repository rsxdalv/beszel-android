#!/usr/bin/env python3
"""Recording TCP proxy for SSH: logs banners and parses the plaintext SSH_MSG_KEXINIT of both sides.

  sshproxy.py --listen 127.0.0.1:45922 --target 127.0.0.1:45921 --out DIR [--once]
Writes DIR/conn<N>-{c2s,s2c}.bin (first 4 KiB of each direction) and DIR/conn<N>-kexinit.json.
"""
import argparse
import asyncio
import json
import os
import struct


def parse_namelists(payload: bytes):
    # payload starts at msg type byte (20), then 16-byte cookie, then 10 name-lists
    assert payload[0] == 20, "not KEXINIT"
    off = 17
    names = ["kex_algorithms", "server_host_key_algorithms", "encryption_c2s", "encryption_s2c", "mac_c2s", "mac_s2c",
             "compression_c2s", "compression_s2c", "languages_c2s", "languages_s2c"]
    out = {}
    for n in names:
        (ln,) = struct.unpack(">I", payload[off:off + 4])
        out[n] = payload[off + 4:off + 4 + ln].decode().split(",") if ln else []
        off += 4 + ln
    out["first_kex_packet_follows"] = bool(payload[off])
    return out


def parse_stream(buf: bytes):
    """returns (banner, kexinit_dict|None)"""
    nl = buf.find(b"\n")
    banner = buf[:nl].rstrip(b"\r").decode(errors="replace")
    rest = buf[nl + 1:]
    kex = None
    if len(rest) >= 6:
        plen, padlen = struct.unpack(">IB", rest[:5])
        payload = rest[5:5 + plen - padlen - 1]
        if payload and payload[0] == 20:
            kex = parse_namelists(payload)
    return banner, kex


async def pipe(r, w, sink: bytearray, cap=4096):
    try:
        while True:
            d = await r.read(65536)
            if not d:
                break
            if len(sink) < cap:
                sink += d[: cap - len(sink)]
            w.write(d)
            await w.drain()
    except Exception:
        pass
    finally:
        try:
            w.close()
        except Exception:
            pass


async def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--listen", required=True)
    ap.add_argument("--target", required=True)
    ap.add_argument("--out", required=True)
    ap.add_argument("--once", action="store_true")
    a = ap.parse_args()
    os.makedirs(a.out, exist_ok=True)
    lh, lp = a.listen.rsplit(":", 1)
    th, tp = a.target.rsplit(":", 1)
    n = 0
    done = asyncio.Event()

    async def handle(cr, cw):
        nonlocal n
        n += 1
        k = n
        sr, sw = await asyncio.open_connection(th, int(tp))
        c2s, s2c = bytearray(), bytearray()
        await asyncio.gather(pipe(cr, sw, c2s), pipe(sr, cw, s2c))
        res = {}
        for name, buf in (("hub(client)", c2s), ("agent(server)", s2c)):
            open(os.path.join(a.out, "conn%d-%s.bin" % (k, "c2s" if name.startswith("hub") else "s2c")), "wb").write(bytes(buf))
            try:
                banner, kex = parse_stream(bytes(buf))
                res[name] = {"banner": banner, "kexinit": kex}
            except Exception as e:  # noqa
                res[name] = {"error": str(e)}
        json.dump(res, open(os.path.join(a.out, "conn%d-kexinit.json" % k), "w"), indent=2)
        print("conn", k, json.dumps(res)[:300], flush=True)
        if a.once:
            done.set()

    srv = await asyncio.start_server(handle, lh, int(lp))
    async with srv:
        if a.once:
            await done.wait()
        else:
            await srv.serve_forever()


asyncio.run(main())
