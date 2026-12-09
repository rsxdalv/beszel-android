#!/usr/bin/env python3
"""Extra hub-behaviour experiments: paused systems, hub restart.   usage: experiments_extra.py paused|restart"""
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
    E.spawn("pausetest", tok, "pause1", ["--session", "4"]).communicate()
    time.sleep(7)
    sid = api("GET", "/api/collections/systems/records")["items"][0]["id"]
    tl.mark("PATCH status=paused")
    api("PATCH", "/api/collections/systems/records/" + sid, {"status": "paused"})
    time.sleep(2)
    tl.mark("agent window 2 (12s) while paused")
    p2 = E.spawn("pausetest", tok, "pause2", ["--session", "12"])
    out = p2.communicate()[0]
    tl.mark("agent window 2 ended")
    for l in out.splitlines():
        print("      agent:", l[:120])
    time.sleep(8)
    tl.mark("PATCH status=pending (resume)")
    api("PATCH", "/api/collections/systems/records/" + sid, {"status": "pending"})
    time.sleep(3)
    tl.mark("agent window 3 (4s) after resume")
    E.spawn("pausetest", tok, "pause3", ["--session", "4"]).communicate()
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


if __name__ == "__main__":
    {"paused": exp_paused, "restart": exp_restart}[sys.argv[1]]()
