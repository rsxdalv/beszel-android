#!/usr/bin/env python3
"""Curate small golden vectors from raw captures into tools/golden/.

Inputs : $BESZEL_TOOLS_DIR/data/capture/{ws-*,ssh,ssh-hub,realhub}  (made by capture-golden.sh / capture-ssh-hub.sh)
Outputs: tools/golden/{ws,ssh,realhub}/..., vectors.json (hex + diagnostic notation + names), *.json renderings.
Needs: pip install cbor2
"""
import json
import os
import shutil
import sys

import cbor2

HERE = os.path.dirname(os.path.abspath(__file__))
TOOLS = os.environ.get("BESZEL_TOOLS_DIR", "/home/user/beszel-tools")
CAP = os.path.join(TOOLS, "data", "capture")
G = os.path.join(HERE, "golden")

STATS = {0: "cpu", 2: "m_GB_deprecated", 3: "mu_GB_deprecated", 4: "mp", 5: "mb_GB_deprecated", 6: "mz_GB_deprecated",
         7: "swap_GB_deprecated", 8: "swap_used_GB_deprecated", 9: "d_disk_total_GiB", 10: "du_disk_used_GiB", 11: "dp_disk_pct",
         12: "dr_deprecated", 13: "dw_deprecated", 16: "ns_deprecated", 17: "nr_deprecated", 20: "t_temperatures",
         21: "efs_extra_fs", 22: "g_gpu", 26: "b_bandwidth_bytes_per_s[sent,recv]", 28: "la_load_avg[1,5,15]", 29: "bat[pct,state]",
         31: "ni_net_ifaces{name:[up/s,down/s,total_up,total_down]}", 32: "dio[read/s,write/s]", 33: "cpub[user,sys,iowait,steal,idle,irq,softirq,nice]",
         34: "cpus_per_core_pct(bytes)", 35: "dios", 36: "f_fans", 37: "bats", 38: "diot", 39: "z_zfs", 40: "wf", 41: "mem_bytes[total,used,buffcache,zfsarc]",
         42: "swap_bytes[total,used]"}
INFO = {0: "h_deprecated", 1: "k_deprecated", 2: "c_deprecated", 3: "t_threads", 4: "m_deprecated", 5: "u_uptime_s", 6: "cpu", 7: "mp", 8: "dp",
        9: "b_deprecated", 10: "v_agent_version", 11: "p_deprecated", 12: "g_gpu_pct", 13: "dt_dash_temp", 14: "os_deprecated",
        18: "bb_bandwidth_bytes", 19: "la", 20: "ct_connection_type(1=ssh,2=ws)", 21: "efs_pct", 22: "sv", 23: "bat[pct,state]", 24: "rdn",
        25: "pu", 26: "wf", 27: "jl"}
DETAILS = {0: "hostname", 1: "kernel", 2: "cores", 3: "threads", 4: "cpu_model", 5: "os(0=linux,1=darwin,2=windows,3=freebsd)", 6: "os_name",
           7: "arch", 8: "podman", 9: "memory_total_bytes", 10: "smart_interval_ns", 11: "zfs_interval_ns", 12: "sockets"}
COMBINED = {0: "stats", 1: "info", 2: "containers", 3: "systemd", 4: "details", 5: "systemd_updated", 6: "monitors"}
ACTIONS = ["GetData", "CheckFingerprint", "GetContainerLogs", "GetContainerInfo", "GetSmartData", "GetSystemdInfo", "GetZfsData",
           "SyncNetworkMonitors", "GetPackageUpdates", "GetSystemdLogs"]


def jsonable(o):
    if isinstance(o, bytes):
        return "hex:" + o.hex()
    if isinstance(o, dict):
        return {str(k): jsonable(v) for k, v in o.items()}
    if isinstance(o, (list, tuple)):
        return [jsonable(x) for x in o]
    return o


def named_combined(cd):
    out = {}
    for k, v in cd.items():
        name = COMBINED.get(k, str(k))
        table = {0: STATS, 1: INFO, 4: DETAILS}.get(k)
        if table and isinstance(v, dict):
            out[name] = {"%s(%d)" % (table.get(kk, "?"), kk): jsonable(vv) for kk, vv in v.items()}
        else:
            out[name] = jsonable(v)
    return out


def cp(src, dst):
    os.makedirs(os.path.dirname(dst), exist_ok=True)
    shutil.copyfile(src, dst)


def readj(path):
    return [json.loads(l) for l in open(path)]


def main():
    shutil.rmtree(os.path.join(G, "ws"), ignore_errors=True)
    shutil.rmtree(os.path.join(G, "ssh"), ignore_errors=True)
    shutil.rmtree(os.path.join(G, "realhub"), ignore_errors=True)
    vec = {"_doc": "Golden vectors captured from the REAL beszel v0.21.2 agent/hub. See docs/PROTOCOL.md and docs/HARNESS.md.",
           "test_hub_key": {
               "private_pem_file": "test_hub_ed25519",
               "public_authorized_keys": open(os.path.join(G, "test_hub_ed25519.pub")).read().strip(),
               "note": "deterministic throwaway key: ed25519 seed = SHA-256(\"beszel-android-test-hub-key-v1\")"},
           "ws": {}, "ssh": {}, "realhub": {}}

    # ---------------- WebSocket (real Go agent <-> stubhub with fixed key) -----------------
    W = os.path.join(CAP, "ws-happy")
    hp = readj(os.path.join(W, "ws-happy.jsonl"))
    up = [r for r in hp if r["kind"] == "http-upgrade-request"][0]
    sig = [r for r in hp if r["kind"] == "signature"][0]
    vec["ws"]["token"] = sig["challenge"]
    vec["ws"]["upgrade_request"] = {"uri": up["uri"], "method": up["method"],
                                    "headers_note": "User-Agent alternates between a Windows and a macOS Chrome string; X-Token/X-Beszel are the only ones the hub reads",
                                    "headers": up["headers"]}
    vec["ws"]["signature"] = {"algorithm": "ed25519 (SSH signature blob = raw 64-byte RFC8032 signature)", "message_utf8": sig["challenge"],
                              "signature_hex": sig["hex"], "verify_with": vec["test_hub_key"]["public_authorized_keys"]}
    files = {
        "req-fingerprint.cbor": "checkfingerprint-req", "resp-fingerprint.cbor": "checkfingerprint-resp",
        "req-getdata-details.cbor": "getdata-details-req", "resp-getdata-details.cbor": "getdata-details-resp",
        "req-getdata-nodetails.cbor": "getdata-nodetails-req", "resp-getdata-nodetails.cbor": "getdata-nodetails-resp",
        "req-getdata-realtime1s.cbor": "getdata-cache1000-req", "resp-getdata-realtime1s.cbor": "getdata-cache1000-resp",
        "req-getdata-nodata.cbor": "getdata-nodata-req", "resp-getdata-nodata.cbor": "getdata-nodata-resp",
        "signature-over-token.bin": None,
    }
    for fn, label in files.items():
        cp(os.path.join(W, fn), os.path.join(G, "ws", fn))
        if label:
            b = open(os.path.join(W, fn), "rb").read()
            vec["ws"][label] = {"file": "ws/" + fn, "hex": b.hex(), "diag": __import__("subprocess").run(
                [os.path.join(TOOLS, "bin", "wirecap"), "diag", b.hex()], capture_output=True, text=True).stdout.strip()}
    # actions
    A = os.path.join(CAP, "ws-actions")
    for fn in sorted(os.listdir(A)):
        if fn.startswith(("req-act-", "resp-act-")):
            cp(os.path.join(A, fn), os.path.join(G, "ws", fn))
    ar = readj(os.path.join(A, "ws-actions.jsonl"))
    vec["ws"]["unsupported_actions_observed"] = [
        {"label": r.get("label"), "result": "agent never answered within %s" % r["after"]} for r in ar if r["kind"] == "timeout" and str(r.get("label", "")).startswith("act-")]
    vec["ws"]["actions_answered_by_real_agent"] = {}
    last_label = None
    for r in ar:
        if r["dir"] == "hub->agent" and str(r.get("label", "")).startswith("act-"):
            last_label = r["label"]
        elif r["dir"] == "agent->hub" and r["kind"] == "cbor" and last_label:
            vec["ws"]["actions_answered_by_real_agent"][last_label] = {"hex": r["hex"], "diag": r["diag"]}
            last_label = None
    # transcripts (hex+diag per frame)
    for sc in ("happy", "badsig", "noverify", "actions"):
        cp(os.path.join(CAP, "ws-" + sc, "ws-%s.jsonl" % sc), os.path.join(G, "ws", "transcript-%s.jsonl" % sc))
    cp(os.path.join(CAP, "ws-happy", "agent.log"), os.path.join(G, "ws", "agent-happy.log"))
    for sc, desc in (("badsig", "hub sends a CheckFingerprint whose signature is corrupted"),
                     ("noverify", "hub sends GetData before any CheckFingerprint")):
        rr = readj(os.path.join(CAP, "ws-" + sc, "ws-%s.jsonl" % sc))
        vec["ws"]["negative_" + sc] = {"description": desc, "agent_answers": [r["hex"] for r in rr if r["dir"] == "agent->hub" and r["kind"] == "cbor"],
                                       "agent_log": [l.split(" ", 2)[-1].strip() for l in open(os.path.join(CAP, "ws-" + sc, "agent.log")) if "ERROR" in l]}

    # combined data golden (real agent bytes) + renderings
    cdb = open(os.path.join(G, "combined-data-with-details.cbor"), "rb").read()
    cd = cbor2.loads(cdb)
    json.dump(named_combined(cd), open(os.path.join(G, "combined-data-with-details.named.json"), "w"), indent=2)
    vec["combined_data_with_details"] = {"file": "combined-data-with-details.cbor", "hex": cdb.hex(), "named": named_combined(cd)}

    # ---------------- SSH (real agent in SSH mode, stub hub client) -----------------
    S = os.path.join(CAP, "ssh")
    for fn in sorted(os.listdir(S)):
        if fn.endswith((".cbor", ".bin")):
            cp(os.path.join(S, fn), os.path.join(G, "ssh", fn))
    cp(os.path.join(S, "ssh-getdata-details.jsonl"), os.path.join(G, "ssh", "transcript-getdata-details.jsonl"))
    for name in ("getdata-details", "getdata-nodetails", "legacy-cbor", "legacy-json", "nostdin-0.21", "checkfingerprint", "unknown-action", "garbage"):
        j = readj(os.path.join(S, "ssh-%s.jsonl" % name))
        ent = {"server_banner": [r for r in j if r["kind"] == "ssh-server-version"][0]["server_version"],
               "client_banner": [r for r in j if r["kind"] == "ssh-server-version"][0]["client_version"]}
        for r in j:
            if r["dir"] == "hub->agent" and r["kind"] == "cbor":
                ent["stdin_hex"], ent["stdin_diag"] = r["hex"], r["diag"]
            if r["dir"] == "agent->hub" and r["kind"] in ("cbor", "json"):
                ent["stdout_kind"] = r["kind"]
                ent["stdout_len"] = r["len"]
                ent["stdout_hex"] = r["hex"] if r["len"] < 700 else r["hex"][:200] + "..."
                ent["stdout_diag"] = r.get("diag", "")[:600] if r["kind"] == "cbor" else bytes.fromhex(r["hex"]).decode()[:600]
        vec["ssh"][name] = ent
    # real hub behaviour
    H = os.path.join(CAP, "ssh-hub")
    if os.path.isdir(H):
        kx = json.load(open(os.path.join(H, "proxy", "conn1-kexinit.json")))
        json.dump(kx, open(os.path.join(G, "ssh", "kexinit-hub-and-agent.json"), "w"), indent=2)
        vec["ssh"]["kexinit"] = kx
        st = readj(os.path.join(H, "stub.jsonl"))
        cp(os.path.join(H, "stub.jsonl"), os.path.join(G, "ssh", "real-hub-to-stub-agent.jsonl"))
        vec["ssh"]["real_hub_requests_seen_by_stub_agent"] = [
            {"t_ms": r["t_ms"], "kind": r["kind"], **{k: r[k] for k in ("type", "user", "client_version", "keytype", "accepted", "wantReply") if k in r},
             **({"hex": r["hex"], "diag": r["diag"]} if r["kind"] == "cbor" and r["dir"] == "hub->agent" else {})} for r in st
            if r["dir"] == "hub->agent"]

    # ---------------- real hub requests to pyagent -----------------
    R = os.path.join(CAP, "realhub")
    if os.path.isdir(R):
        for mode in ("universal", "persystem"):
            j = readj(os.path.join(R, "realhub-%s.jsonl" % mode))
            tok = open(os.path.join(R, "universal_token.txt" if mode == "universal" else "persystem_token.txt")).read().strip()
            reqs = []
            for r in j:
                if r["dir"] == "hub->agent":
                    b = bytes.fromhex(r["hex"])
                    reqs.append({"t_s": r["t"], "action": r["kind"], "hex": r["hex"], "decoded": jsonable(cbor2.loads(b))})
            vec["realhub"][mode] = {"token": tok, "requests_in_order": reqs}
        vec["realhub"]["hub_public_key"] = open(os.path.join(R, "hub_pubkey.txt")).read().strip()
        vec["realhub"]["note"] = ("Requests recorded by tools/pyagent from a REAL hub. The hub key above belongs to the throwaway local hub that "
                                  "produced them; verify the fingerprint signature (key 0 of CheckFingerprint data) over the token's UTF-8 bytes with it.")
        cp(os.path.join(R, "realhub-universal.jsonl"), os.path.join(G, "realhub", "realhub-universal.jsonl"))
        cp(os.path.join(R, "realhub-persystem.jsonl"), os.path.join(G, "realhub", "realhub-persystem.jsonl"))

    json.dump(vec, open(os.path.join(G, "vectors.json"), "w"), indent=1)
    total = sum(os.path.getsize(os.path.join(d, f)) for d, _, fs in os.walk(G) for f in fs)
    print("golden written, total %d bytes" % total)


if __name__ == "__main__":
    main()
