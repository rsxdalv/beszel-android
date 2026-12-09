#!/usr/bin/env python3
"""Extra hub-behaviour experiments: paused systems, hub restart.   usage: experiments_extra.py paused|restart|cadence|datakey7|quickreconnect"""
import os
import subprocess
import sys
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import experiments as E  # noqa: E402

api = E.api


class Timeline:
    """background poller printing every status change of system `name` plus manual event marks"""

    def __init__(self, name):
        self.name, self.t0, self.stop, self.last = name, time.time(), False, None
        self.th = threading.Thread(target=self.run, daemon=True)
        self.th.start()

    def mark(self, text):
        print("  t=%6.2f  -- %s" % (time.time() - self.t0, text), flush=True)

    def run(self):
        while not self.stop:
            try:
                st = E.status_of(self.name)
            except Exception:  # noqa
                st = "?"
            if st != self.last:
                print("  t=%6.2f  status=%s" % (time.time() - self.t0, st), flush=True)
                self.last = st
            time.sleep(0.1)


def exp_paused():
    print("== paused system: agent connects while system is paused ==")
    E.reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    tl = Timeline("pausetest")
    tl.mark("agent window 1 (4s)")
    E.spawn("pausetest", tok, "pause", ["--session", "4"]).communicate()
    time.sleep(7)
    sid = api("GET", "/api/collections/systems/records")["items"][0]["id"]
    tl.mark("PATCH status=paused")
    api("PATCH", "/api/collections/systems/records/" + sid, {"status": "paused"})
    time.sleep(2)
    tl.mark("agent window 2 (12s) while paused")
    p2 = E.spawn("pausetest", tok, "pause", ["--session", "12"])
    out = p2.communicate()[0]
    tl.mark("agent window 2 ended")
    for l in out.splitlines():
        print("      agent:", l[:120])
    time.sleep(8)
    tl.mark("PATCH status=pending (resume)")
    api("PATCH", "/api/collections/systems/records/" + sid, {"status": "pending"})
    time.sleep(3)
    tl.mark("agent window 3 (4s) after resume")
    E.spawn("pausetest", tok, "pause", ["--session", "4"]).communicate()
    time.sleep(8)
    tl.stop = True


def exp_restart():
    print("== hub restart with registered systems ==")
    E.reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1, "permanent": 1})["token"]
    E.spawn("rs", tok, "rs1", ["--session", "3"]).communicate()
    time.sleep(6)
    print("  before restart:", E.status_of("rs"))
    subprocess.run([os.path.join(HERE, "hub.sh"), "restart"], stdout=subprocess.DEVNULL)
    if os.path.exists(E.hubctl.TOKEN_FILE):
        os.remove(E.hubctl.TOKEN_FILE)
    tl = Timeline("rs")
    time.sleep(25)
    tl.mark("permanent universal token survived restart? reconnect with the same token")
    out = E.spawn("rs", tok, "rs1", ["--session", "3"]).communicate()[0]
    print("   agent:", [l[:100] for l in out.splitlines()[:4]])
    time.sleep(8)
    tl.stop = True
    print("  systems:", len(E.systems()))


def exp_cadence():
    """one long connection: when does the hub send GetData / extra requests (log timestamps are agent-side wall clock)"""
    import json
    print("== cadence: one 215s connection, list every hub request with its offset ==")
    E.reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    log = os.path.join(E.OUT, "cadence.jsonl")
    if os.path.exists(log):
        os.remove(log)
    E.spawn("cadence", tok, "cadence", ["--session", "215"], log=log).communicate()
    t0 = None
    prev = None
    for line in open(log):
        r = json.loads(line)
        if r["kind"] == "connected":
            t0 = r["ts"]
        if r["dir"] == "hub->agent" and t0 is not None:
            gap = "" if prev is None or r["kind"] != "GetData" else "  (+%.2fs since previous GetData)" % (r["ts"] - prev)
            print("  t=%7.2fs  %-20s id=%s%s" % (r["ts"] - t0, r["kind"], r.get("id"), gap))
            if r["kind"] == "GetData":
                prev = r["ts"]
    n = api("GET", "/api/collections/system_stats/records?perPage=1")["totalItems"]
    print("  system_stats rows written:", n)


def exp_datakey7():
    """GetData answered through the generic Data field (AgentResponse key 7) instead of legacy key 1"""
    print("== GetData answered with AgentResponse key 7 (raw CBOR embedded) ==")
    E.reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    E.spawn("dk7", tok, "dk7", ["--session", "5", "--data-key", "7"]).communicate()
    s = api("GET", "/api/collections/systems/records")["items"]
    print("  systems:", [(x["name"], x["status"]) for x in s])
    print("  info:", s[0]["info"] if s else None)
    print("  system_stats rows:", api("GET", "/api/collections/system_stats/records?perPage=1")["totalItems"])


def exp_quickreconnect():
    """reconnect BEFORE the 5s down-delay expires: does the hub ever flip the system to down?"""
    print("== quick reconnect: window 1 (3s), gap 2s, window 2 (3s), same fingerprint ==")
    E.reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    tl = Timeline("qr")
    tl.mark("window 1")
    E.spawn("qr", tok, "qr", ["--session", "3"]).communicate()
    tl.mark("window 1 closed; sleeping 2s")
    time.sleep(2)
    tl.mark("window 2")
    E.spawn("qr", tok, "qr", ["--session", "3"]).communicate()
    tl.mark("window 2 closed")
    time.sleep(8)
    tl.stop = True
    print("  system_stats rows:", api("GET", "/api/collections/system_stats/records?perPage=1")["totalItems"],
          " systems:", len(E.systems()))


if __name__ == "__main__":
    {"paused": exp_paused, "restart": exp_restart, "cadence": exp_cadence, "datakey7": exp_datakey7,
     "quickreconnect": exp_quickreconnect}[sys.argv[1]]()
