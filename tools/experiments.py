#!/usr/bin/env python3
"""Empirical hub-behaviour experiments (timing, token/fingerprint rules, payload tolerance).

Drives the REAL hub (tools/hub.sh) with tools/pyagent/pyagent.py and polls the hub API.
Usage: tools/experiments.py [sleepy|replace|fingerprint|tokens|payload|all]   (hub is reset first)
Needs: pip install websockets cbor2 cryptography
"""
import importlib.machinery
import importlib.util
import json
import os
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.environ.get("BESZEL_TOOLS_DIR", "/home/user/beszel-tools")
OUT = os.path.join(TOOLS, "data", "experiments")
os.makedirs(OUT, exist_ok=True)
loader = importlib.machinery.SourceFileLoader("hubctl", os.path.join(HERE, "hubctl"))
spec = importlib.util.spec_from_loader("hubctl", loader)
hubctl = importlib.util.module_from_spec(spec)
loader.exec_module(hubctl)
PYAGENT = os.path.join(HERE, "pyagent", "pyagent.py")
HUB = hubctl.HUB


def api(method, path, body=None):
    return hubctl.http(method, path, body, token=hubctl.tok())


def systems():
    return api("GET", "/api/collections/systems/records?perPage=200")["items"]


def status_of(name):
    for s in systems():
        if s["name"] == name:
            return s["status"]
    return None


def reset_hub():
    subprocess.run([os.path.join(HERE, "hub.sh"), "reset"], check=True, stdout=subprocess.DEVNULL)
    if os.path.exists(hubctl.TOKEN_FILE):
        os.remove(hubctl.TOKEN_FILE)


def spawn(name, token, state, extra=(), log=None, version=None):
    key = api("GET", "/api/beszel/info")["key"]
    cmd = [sys.executable, PYAGENT, "--hub-url", HUB, "--token", token, "--key", key, "--name", name,
           "--state-dir", os.path.join(OUT, "state-" + state), "--log", log or os.path.join(OUT, state + ".jsonl")]
    if version:
        cmd += ["--version", version]
    cmd += list(extra)
    return subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def watch(name, secs, proc=None, period=0.1):
    """poll status of system `name`; return list of (t, status) transitions"""
    t0 = time.time()
    last = object()
    out = []
    while time.time() - t0 < secs:
        try:
            st = status_of(name)
        except Exception as e:  # noqa
            st = "api-error"
        if st != last:
            out.append((round(time.time() - t0, 2), st))
            last = st
        time.sleep(period)
        if proc and proc.poll() is not None and secs > 600:
            break
    return out


def p(*a):
    print(*a, flush=True)


def exp_sleepy():
    p("== sleepy: connect for 8s, disconnect, stay away 80s (Status alert min=1), reconnect ==")
    reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1, "permanent": 0})["token"]
    t_start = time.time()
    a = spawn("sleepy1", tok, "sleepy", ["--session", "8"])
    # wait for the system to exist, then add Status alert (min=1)
    for _ in range(100):
        if status_of("sleepy1"):
            break
        time.sleep(0.1)
    sid = [s for s in systems() if s["name"] == "sleepy1"][0]["id"]
    api("POST", "/api/beszel/user-alerts", {"name": "Status", "value": 1, "min": 1, "systems": [sid], "overwrite": True})
    tl = []
    t0 = time.time()
    t0_abs = t0
    last = None
    alert_trig_at = None
    reconnect_at = 85
    a2 = None
    reconnect_t = None
    resolved = False
    while time.time() - t0 < reconnect_at + 20:
        now = time.time() - t0
        st = status_of("sleepy1")
        if st != last:
            tl.append((round(now, 2), "status=" + str(st)))
            last = st
        al = api("GET", "/api/collections/alerts/records?filter=" + urllib.parse.quote('system="%s"' % sid))["items"]
        trig = al[0]["triggered"] if al else None
        if trig and alert_trig_at is None:
            alert_trig_at = round(now, 2)
            tl.append((alert_trig_at, "alert Status triggered=true"))
        if a2 is None and now >= reconnect_at:
            a2 = spawn("sleepy1", tok, "sleepy", ["--session", "8"])
            reconnect_t = round(time.time() - t0, 2)
            tl.append((reconnect_t, "agent reconnects"))
        if a2 is not None and trig is False and alert_trig_at is not None and not resolved:
            resolved = True
            tl.append((round(now, 2), "alert Status triggered=false (resolved)"))
        time.sleep(0.1)
    for t, e in tl:
        p("  t=%6.2fs  %s" % (t, e))
    # precise close->down latency from the agent log (wall clock)
    recs = [json.loads(l) for l in open(os.path.join(OUT, "sleepy.jsonl"))]
    for r in recs:
        if r["kind"] in ("connected", "session-timeout"):
            p("  agent %-16s at t=%.2fs (hub-poll clock)" % (r["kind"], r["ts"] - (time.time() - (time.time() - t0) ) - 0 if False else r["ts"] - t0_abs))
    n_sys = len(systems())
    n_stats = api("GET", "/api/collections/system_stats/records?perPage=1")["totalItems"]
    hist = api("GET", "/api/collections/alerts_history/records?perPage=20")
    p("  systems=%d system_stats_records=%d alerts_history=%d" % (n_sys, n_stats, hist["totalItems"]))
    for proc in (a, a2):
        if proc and proc.poll() is None:
            proc.terminate()


def exp_replace():
    p("== replace: two agents, same token+fingerprint, simultaneously ==")
    reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    a = spawn("dup", tok, "dup1", ["--fingerprint", "f" * 48, "--log", os.path.join(OUT, "dup-a.jsonl")])
    time.sleep(3)
    b = spawn("dup", tok, "dup2", ["--fingerprint", "f" * 48, "--log", os.path.join(OUT, "dup-b.jsonl")])
    time.sleep(6)
    p("  systems:", [(s["name"], s["status"]) for s in systems()])
    p("  agent A exited:", a.poll(), " agent B exited:", b.poll())
    for x in (a, b):
        if x.poll() is None:
            x.terminate()
    try:
        out = a.communicate(timeout=5)[0]
        p("  agent A last lines:", [l[:90] for l in out.strip().splitlines()[-3:]])
    except Exception:
        pass


def exp_fingerprint():
    p("== fingerprint: same universal token, DIFFERENT fingerprint ==")
    reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    a = spawn("fpA", tok, "fpA", ["--fingerprint", "a" * 48, "--session", "5"])
    time.sleep(7)
    b = spawn("fpB", tok, "fpB", ["--fingerprint", "b" * 48, "--session", "5"])
    time.sleep(7)
    p("  systems after 2 distinct fingerprints:", [(s["name"], s["status"], s["host"], s["port"]) for s in systems()])
    fps = api("GET", "/api/collections/fingerprints/records")["items"]
    p("  fingerprints rows:", [(f["system"], f["token"][:8] + "...", f["fingerprint"][:8] + "...") for f in fps])
    p("== per-system token, wrong fingerprint after first bind ==")
    ps = json.loads(subprocess.check_output([os.path.join(HERE, "hubctl"), "add-system", "--host", "10.0.0.9", "--port", "45876",
                                             "--name", "persys", "--token", "persys-token-1"], text=True))
    c = spawn("persys", "persys-token-1", "ps1", ["--fingerprint", "c" * 48, "--session", "4"])
    time.sleep(6)
    p("  after first connect:", status_of("persys"), api("GET", "/api/collections/fingerprints/records?filter=" + urllib.parse.quote('token="persys-token-1"'))["items"][0]["fingerprint"][:8] + "...")
    d = spawn("persys", "persys-token-1", "ps2", ["--fingerprint", "d" * 48, "--session", "4"])
    time.sleep(6)
    out = d.communicate(timeout=10)[0]
    p("  wrong-fingerprint agent output:", [l[:110] for l in out.strip().splitlines()])
    p("  persys status:", status_of("persys"))


def exp_tokens():
    p("== handshake rejection codes ==")
    reset_hub()
    import http.client
    u = urllib.parse.urlparse(HUB)

    def try_hs(headers, label):
        c = http.client.HTTPConnection(u.hostname, u.port, timeout=5)
        h = {"Connection": "Upgrade", "Upgrade": "websocket", "Sec-WebSocket-Version": "13",
             "Sec-WebSocket-Key": "dGhlIHNhbXBsZSBub25jZQ=="}
        h.update(headers)
        c.request("GET", "/api/beszel/agent-connect", headers=h)
        r = c.getresponse()
        body = r.read(100)
        p("  %-40s -> HTTP %d %r" % (label, r.status, body))
        c.close()

    try_hs({}, "no X-Token / X-Beszel")
    try_hs({"X-Token": "abc"}, "X-Token only")
    try_hs({"X-Beszel": "0.21.2"}, "X-Beszel only")
    try_hs({"X-Token": "unknown-token", "X-Beszel": "0.21.2"}, "unknown token")
    try_hs({"X-Token": "x" * 65, "X-Beszel": "0.21.2"}, "token > 64 chars")
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    try_hs({"X-Token": tok, "X-Beszel": "notsemver"}, "valid universal token, bad version")
    try_hs({"X-Token": tok, "X-Beszel": "0.21.2"}, "valid universal token, good version (101 expected)")
    p("== universal token lifecycle ==")
    a = spawn("lifeA", tok, "lifeA", ["--fingerprint", "1" * 48, "--session", "4"])
    time.sleep(6)
    p("  registered:", status_of("lifeA"))
    api("POST", "/api/beszel/universal-token", {"enable": 0, "token": tok})
    p("  universal token disabled. Reconnect SAME fingerprint:")
    b = spawn("lifeA", tok, "lifeA2", ["--fingerprint", "1" * 48, "--session", "4"])
    time.sleep(3)
    p("   ->", status_of("lifeA"))
    time.sleep(4)
    p("  NEW fingerprint with disabled token:")
    c = spawn("lifeC", tok, "lifeC", ["--fingerprint", "2" * 48, "--session", "4"])
    time.sleep(5)
    out = c.communicate(timeout=10)[0]
    p("   ->", [l[:110] for l in out.strip().splitlines()[:3]], "systems:", [s["name"] for s in systems()])


def exp_payload():
    p("== payload tolerance (each variant uses its own system) ==")
    reset_hub()
    tok = api("POST", "/api/beszel/universal-token", {"enable": 1})["token"]
    for variant in ["minimal", "ints", "nodetails", "badutf8", "canonical"]:
        name = "pl-" + variant
        a = spawn(name, tok, "pl-" + variant, ["--payload", variant, "--fingerprint", (variant * 10).encode().hex()[:48].ljust(48, "0")])
        time.sleep(4)
        st = status_of(name)
        info = [s for s in systems() if s["name"] == name]
        stats = None
        if info:
            stats = api("GET", "/api/collections/system_stats/records?filter=" + urllib.parse.quote('system="%s"' % info[0]["id"]))["totalItems"]
        p("  %-10s status=%s info=%s stats_records=%s" % (variant, st, json.dumps(info[0]["info"]) if info else None, stats))
        a.terminate()
        time.sleep(1)
    p("  hub log tail:")
    p(subprocess.run([os.path.join(HERE, "hub.sh"), "logs", "8"], capture_output=True, text=True).stdout[-1200:])


EXPS = {"sleepy": exp_sleepy, "replace": exp_replace, "fingerprint": exp_fingerprint, "tokens": exp_tokens,
        "payload": exp_payload}

if __name__ == "__main__":
    which = sys.argv[1] if len(sys.argv) > 1 else "all"
    for name, fn in EXPS.items():
        if which in ("all", name):
            fn()
