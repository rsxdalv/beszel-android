// goldengen: produces CBOR golden vectors with the REAL Beszel v0.21.2 structs + fxamacker/cbor, and can decode
// Kotlin-produced bytes with the same structs (interop check).
//
// Usage (needs the Beszel v0.21.2 module tree; see core/src/test/golden/README.txt):
//   go run ./cmd/goldengen gen <outdir>       writes *.cbor
//   go run ./cmd/goldengen decode <file.cbor> kind   (kind: response | combined | request) prints JSON + diagnostic
package main

import (
	"crypto/ed25519"
	"encoding/hex"
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"

	"github.com/fxamacker/cbor/v2"
	"github.com/henrygd/beszel/internal/common"
	"github.com/henrygd/beszel/internal/entities/smart"
	"github.com/henrygd/beszel/internal/entities/system"
	"golang.org/x/crypto/ssh"
)

func must(err error) {
	if err != nil {
		panic(err)
	}
}

func write(dir, name string, v any) {
	b, err := cbor.Marshal(v)
	must(err)
	must(os.WriteFile(filepath.Join(dir, name+".cbor"), b, 0o644))
	fmt.Printf("%-28s %d bytes\n", name, len(b))
}

func main() {
	if len(os.Args) >= 3 && os.Args[1] == "gen" {
		gen(os.Args[2])
		return
	}
	if len(os.Args) >= 4 && os.Args[1] == "decode" {
		decode(os.Args[2], os.Args[3])
		return
	}
	if len(os.Args) >= 4 && os.Args[1] == "sig" {
		sig(os.Args[2], os.Args[3])
		return
	}
	fmt.Println("usage: goldengen gen <dir> | decode <file> response|combined|request | sig <seed-string> <token>")
	os.Exit(2)
}

func gen(dir string) {
	must(os.MkdirAll(dir, 0o755))
	sig := -55.0
	cd := system.CombinedData{
		Stats: system.Stats{
			Cpu: 12.35, Mem: 8, MemUsed: 3, MemPct: 37.5, MemBuffCache: 2, Swap: 2, SwapUsed: 0.5,
			DiskTotal: 128, DiskUsed: 64, DiskPct: 50,
			Temperatures: map[string]float64{"cpu-thermal": 41.23, "battery": 30},
			ExtraFs: map[string]*system.FsStats{"sdcard": {
				DiskTotal: 64, DiskUsed: 16, TotalRead: 5, TotalWrite: 6, DiskReadBytes: 7, DiskWriteBytes: 8}},
			Bandwidth:         [2]uint64{1000000, 2000000},
			LoadAvg:           [3]float64{0.5, 0.75, 1},
			Battery:           system.Battery{87, 4},
			NetworkInterfaces: map[string][4]uint64{"wlan0": {1000000, 2000000, 3000000, 12000000}},
			DiskIO:            [2]uint64{1000000, 500000},
			CpuCoresUsage:     system.Uint8Slice{10, 20, 30, 40, 50, 60, 70, 80},
			DiskIOTotal:       [2]uint64{2000000, 1000000},
			WiFi:              map[string]int8{"wlan0": -55},
			MemBytes:          [4]uint64{8589934592, 3221225472, 2147483648, 0},
			SwapBytes:         [2]uint64{2147483648, 536870912},
		},
		Info: system.Info{
			Threads: 8, Uptime: 86402, Cpu: 12.35, MemPct: 37.5, DiskPct: 50, AgentVersion: "0.21.2",
			DashboardTemp: 41.23, BandwidthBytes: 3000000, LoadAvg: [3]float64{0.5, 0.75, 1},
			ConnectionType: system.ConnectionTypeWebSocket, ExtraFsPct: map[string]float64{"sdcard": 25},
			Battery: system.Battery{87, 4}, WiFi: map[string]system.WiFi{"wlan0": {Signal: &sig}},
		},
		Details: &system.Details{
			Hostname: "Pixel-Test", Kernel: "5.10.177-android13", Cores: 8, Threads: 8, CpuModel: "Test SoC",
			Os: system.Linux, OsName: "Android 14 (API 34) (Google Pixel 7)", Arch: "arm64", MemoryTotal: 8589934592,
		},
	}
	// Minimal data: what a phone with almost nothing available sends (all optional parts absent)
	minimal := system.CombinedData{
		Stats: system.Stats{Cpu: 1.5},
		Info:  system.Info{Uptime: 5, Cpu: 1.5, AgentVersion: "0.21.2", ConnectionType: system.ConnectionTypeWebSocket},
	}
	id := uint32(7)
	write(dir, "combined_full", cd)
	write(dir, "combined_minimal", minimal)
	write(dir, "response_getdata", common.AgentResponse{Id: &id, SystemData: &cd})
	write(dir, "response_getdata_ssh_noid", common.AgentResponse{SystemData: &cd})
	write(dir, "response_fingerprint", common.AgentResponse{Id: &id, Fingerprint: &common.FingerprintResponse{Fingerprint: "0123456789abcdef0123456789abcdef0123456789abcdef"}})
	write(dir, "response_fingerprint_sysinfo", common.AgentResponse{Id: &id, Fingerprint: &common.FingerprintResponse{
		Fingerprint: "0123456789abcdef0123456789abcdef0123456789abcdef", Hostname: "Pixel-Test", Port: "45876", Name: "My Phone"}})
	empty := ""
	write(dir, "response_string_empty", common.AgentResponse{Id: &id, String: &empty})
	write(dir, "response_smart_empty", common.AgentResponse{Id: &id, SmartData: map[string]smart.SmartData{}})
	nilData, _ := cbor.Marshal(nil)
	write(dir, "response_zfs_nil", common.AgentResponse{Id: &id, Data: nilData})
	pu, _ := cbor.Marshal(system.PackageUpdates{})
	write(dir, "response_package_updates_empty_go", common.AgentResponse{Id: &id, Data: pu})
	write(dir, "response_error", common.AgentResponse{Id: &id, Error: "unsupported operation"})
	// hub -> agent
	sigBytes := make([]byte, 64)
	for i := range sigBytes {
		sigBytes[i] = byte(i)
	}
	write(dir, "request_getdata", common.HubRequest[any]{Action: common.GetData, Data: common.DataRequestOptions{CacheTimeMs: 60000, IncludeDetails: true}, Id: &id})
	write(dir, "request_getdata_realtime", common.HubRequest[any]{Action: common.GetData, Data: common.DataRequestOptions{CacheTimeMs: 1000}, Id: &id})
	write(dir, "request_checkfingerprint", common.HubRequest[any]{Action: common.CheckFingerprint, Data: common.FingerprintRequest{Signature: sigBytes, NeedSysInfo: true}, Id: &id})
	write(dir, "request_ssh_getdata_noid", common.HubRequest[any]{Action: common.GetData, Data: common.DataRequestOptions{CacheTimeMs: 60000, IncludeDetails: true}})
	write(dir, "request_smart", common.HubRequest[any]{Action: common.GetSmartData, Id: &id})
}

func decode(file, kind string) {
	data, err := os.ReadFile(file)
	must(err)
	diag, derr := cbor.Diagnose(data)
	if derr == nil {
		fmt.Println("DIAG:", diag)
	}
	var out any
	switch kind {
	case "response":
		var r common.AgentResponse
		must(cbor.Unmarshal(data, &r))
		out = r
	case "combined":
		var c system.CombinedData
		must(cbor.Unmarshal(data, &c))
		out = c
	case "request":
		var r common.HubRequest[cbor.RawMessage]
		must(cbor.Unmarshal(data, &r))
		out = r
	}
	j, err := json.Marshal(out)
	must(err)
	fmt.Println("JSON:", string(j))
}

// sig prints what a real hub would send for the CheckFingerprint challenge: the authorized_keys line of an ed25519
// key (derived from the 32-byte seed = the padded string) and the raw 64 byte signature blob over the token,
// produced exactly like hub/ws/handlers.go does (ssh.Signer.Sign(nil, token)).
func sig(seedStr, token string) {
	seed := make([]byte, ed25519.SeedSize)
	copy(seed, seedStr)
	priv := ed25519.NewKeyFromSeed(seed)
	signer, err := ssh.NewSignerFromKey(priv)
	must(err)
	s, err := signer.Sign(nil, []byte(token))
	must(err)
	fmt.Printf("KEY=%s", ssh.MarshalAuthorizedKey(signer.PublicKey()))
	fmt.Printf("FORMAT=%s\n", s.Format)
	fmt.Printf("SIG=%s\n", hex.EncodeToString(s.Blob))
}
