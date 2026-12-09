// wirecap: wire-capture helpers built against the REAL beszel v0.21.2 packages.
// build-reference.sh copies this directory to <src>/internal/cmd/wirecap and builds it to
// $BESZEL_TOOLS_DIR/bin/wirecap.
//
//	wirecap genkey  <private.pem> <public.pub>      deterministic test hub key (ed25519)
//	wirecap stubhub [flags]                         WebSocket stub HUB; the real Go agent dials it
//	wirecap sshclient [flags]                       SSH stub HUB client; dials the real Go agent
//	wirecap sshserver [flags]                       SSH stub AGENT; the real hub dials it
//	wirecap diag <file.cbor|hex>                    print CBOR diagnostic notation
package main

import (
	"bytes"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"flag"
	"fmt"
	"io"
	"log"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/fxamacker/cbor/v2"
	"github.com/henrygd/beszel/internal/common"
	"github.com/henrygd/beszel/internal/entities/system"
	"github.com/lxzan/gws"
	"golang.org/x/crypto/ssh"
)

func main() {
	if len(os.Args) < 2 {
		log.Fatal("usage: wirecap genkey|stubhub|sshclient|sshserver|diag ...")
	}
	cmd, args := os.Args[1], os.Args[2:]
	switch cmd {
	case "genkey":
		genKey(args)
	case "stubhub":
		stubHub(args)
	case "sshclient":
		sshClient(args)
	case "sshserver":
		sshServer(args)
	case "diag":
		diag(args)
	default:
		log.Fatalf("unknown command %q", cmd)
	}
}

// ---------------------------------------------------------------- helpers

func diagnose(b []byte) string {
	s, err := cbor.Diagnose(b)
	if err != nil {
		return "<diag error: " + err.Error() + ">"
	}
	return s
}

func loadSigner(path string) ssh.Signer {
	pemBytes, err := os.ReadFile(path)
	if err != nil {
		log.Fatal(err)
	}
	s, err := ssh.ParsePrivateKey(pemBytes)
	if err != nil {
		log.Fatal(err)
	}
	return s
}

func genKey(args []string) {
	if len(args) != 2 {
		log.Fatal("genkey <private.pem> <public.pub>")
	}
	seed := sha256.Sum256([]byte("beszel-android-test-hub-key-v1"))
	priv := ed25519.NewKeyFromSeed(seed[:])
	blk, err := ssh.MarshalPrivateKey(priv, "beszel-android test hub key (throwaway)")
	if err != nil {
		log.Fatal(err)
	}
	if err := os.WriteFile(args[0], pem.EncodeToMemory(blk), 0o600); err != nil {
		log.Fatal(err)
	}
	signer, _ := ssh.NewSignerFromSigner(priv)
	pub := strings.TrimSpace(string(ssh.MarshalAuthorizedKey(signer.PublicKey())))
	if err := os.WriteFile(args[1], []byte(pub+"\n"), 0o644); err != nil {
		log.Fatal(err)
	}
	fmt.Println(pub)
}

func diag(args []string) {
	var data []byte
	if len(args) == 1 {
		if b, err := os.ReadFile(args[0]); err == nil {
			data = b
		} else if b, err := hex.DecodeString(strings.TrimSpace(args[0])); err == nil {
			data = b
		}
	} else {
		data, _ = io.ReadAll(os.Stdin)
	}
	fmt.Println(diagnose(data))
}

// transcript writes jsonl + raw files.
type transcript struct {
	mu    sync.Mutex
	dir   string
	f     *os.File
	start time.Time
	n     int
}

func newTranscript(dir, name string) *transcript {
	if err := os.MkdirAll(dir, 0o755); err != nil {
		log.Fatal(err)
	}
	f, err := os.Create(filepath.Join(dir, name+".jsonl"))
	if err != nil {
		log.Fatal(err)
	}
	return &transcript{dir: dir, f: f, start: time.Now()}
}

func (t *transcript) event(dir, kind string, data []byte, extra map[string]any) {
	t.mu.Lock()
	defer t.mu.Unlock()
	t.n++
	rec := map[string]any{
		"seq": t.n, "t_ms": time.Since(t.start).Milliseconds(), "dir": dir, "kind": kind,
	}
	if data != nil {
		rec["len"] = len(data)
		rec["hex"] = hex.EncodeToString(data)
		if kind == "cbor" {
			rec["diag"] = diagnose(data)
		}
	}
	for k, v := range extra {
		rec[k] = v
	}
	b, _ := json.Marshal(rec)
	t.f.Write(append(b, '\n'))
	log.Printf("%-12s %-8s len=%d %v", dir, kind, len(data), extra)
}

func (t *transcript) save(name string, data []byte) {
	_ = os.WriteFile(filepath.Join(t.dir, name), data, 0o644)
}

// ---------------------------------------------------------------- stub hub (WS)

type stubHandler struct {
	gws.BuiltinEventHandler
	tr   *transcript
	msgs chan []byte
	done chan struct{}
}

func (h *stubHandler) OnPing(c *gws.Conn, p []byte) {
	h.tr.event("agent->hub", "ping", p, nil)
	_ = c.WritePong(p)
}
func (h *stubHandler) OnPong(c *gws.Conn, p []byte) { h.tr.event("agent->hub", "pong", p, nil) }
func (h *stubHandler) OnClose(c *gws.Conn, err error) {
	h.tr.event("agent->hub", "close", nil, map[string]any{"err": fmt.Sprint(err)})
	select {
	case <-h.done:
	default:
		close(h.done)
	}
}
func (h *stubHandler) OnMessage(c *gws.Conn, m *gws.Message) {
	defer m.Close()
	b := append([]byte(nil), m.Data.Bytes()...)
	h.tr.event("agent->hub", "cbor", b, map[string]any{"opcode": int(m.Opcode)})
	select {
	case h.msgs <- b:
	default:
	}
}

func stubHub(args []string) {
	fs := flag.NewFlagSet("stubhub", flag.ExitOnError)
	listen := fs.String("listen", "127.0.0.1:8099", "listen addr")
	keyPath := fs.String("key", "", "hub private key (ssh PEM)")
	token := fs.String("token", "test-token-0001", "expected X-Token")
	out := fs.String("out", "./out", "output dir")
	scenario := fs.String("scenario", "happy", "happy|badsig|noverify|actions|silent")
	needSys := fs.Bool("needsysinfo", true, "set NeedSysInfo in fingerprint request")
	wait := fs.Duration("wait", 4*time.Second, "per-request wait for unanswered requests")
	_ = fs.Parse(args)
	signer := loadSigner(*keyPath)

	tr := newTranscript(*out, "ws-"+*scenario)
	h := &stubHandler{tr: tr, msgs: make(chan []byte, 64), done: make(chan struct{})}
	upg := gws.NewUpgrader(h, &gws.ServerOption{})
	var once sync.Once
	mux := http.NewServeMux()
	mux.HandleFunc("/api/beszel/agent-connect", func(w http.ResponseWriter, r *http.Request) {
		hdr := map[string]any{"method": r.Method, "uri": r.RequestURI, "host": r.Host, "headers": r.Header}
		tr.event("agent->hub", "http-upgrade-request", nil, hdr)
		if r.Header.Get("X-Token") != *token || r.Header.Get("X-Beszel") == "" {
			w.WriteHeader(401)
			return
		}
		conn, err := upg.Upgrade(w, r)
		if err != nil {
			log.Print("upgrade:", err)
			return
		}
		once.Do(func() {
			go conn.ReadLoop()
			go runScenario(conn, h, tr, signer, *token, *scenario, *needSys, *wait)
		})
	})
	srv := &http.Server{Addr: *listen, Handler: mux}
	go func() {
		<-h.done
		time.Sleep(500 * time.Millisecond)
		_ = srv.Close()
	}()
	log.Printf("stub hub listening on %s, scenario %s", *listen, *scenario)
	if err := srv.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
		log.Fatal(err)
	}
	fmt.Println("done")
}

type sender struct {
	c    *gws.Conn
	tr   *transcript
	h    *stubHandler
	next uint32
}

func (s *sender) send(label string, action common.WebSocketAction, data any, id *uint32) {
	req := common.HubRequest[any]{Action: action, Data: data, Id: id}
	b, err := cbor.Marshal(req)
	if err != nil {
		log.Fatal(err)
	}
	s.tr.event("hub->agent", "cbor", b, map[string]any{"label": label})
	s.tr.save(fmt.Sprintf("req-%s.cbor", label), b)
	_ = s.c.WriteMessage(gws.OpcodeBinary, b)
}

// await waits for the next agent message (or timeout) and saves it under label.
func (s *sender) await(label string, d time.Duration) []byte {
	select {
	case b := <-s.h.msgs:
		s.tr.save(fmt.Sprintf("resp-%s.cbor", label), b)
		return b
	case <-time.After(d):
		s.tr.event("agent->hub", "timeout", nil, map[string]any{"label": label, "after": d.String()})
		return nil
	case <-s.h.done:
		return nil
	}
}

func (s *sender) req(label string, action common.WebSocketAction, data any, d time.Duration) []byte {
	s.next++
	id := s.next
	s.send(label, action, data, &id)
	return s.await(label, d)
}

func runScenario(c *gws.Conn, h *stubHandler, tr *transcript, signer ssh.Signer, token, scenario string, needSys bool, wait time.Duration) {
	s := &sender{c: c, tr: tr, h: h}
	sig, err := signer.Sign(nil, []byte(token))
	if err != nil {
		log.Fatal(err)
	}
	tr.event("hub", "signature", sig.Blob, map[string]any{"format": sig.Format, "challenge": token, "pubkey": strings.TrimSpace(string(ssh.MarshalAuthorizedKey(signer.PublicKey())))})
	tr.save("signature-over-token.bin", sig.Blob)

	fp := common.FingerprintRequest{Signature: sig.Blob, NeedSysInfo: needSys}
	switch scenario {
	case "silent":
		time.Sleep(10 * time.Second)
	case "noverify":
		// GetData before the fingerprint challenge: agent must refuse (never answers)
		s.req("getdata-unverified", common.GetData, common.DataRequestOptions{CacheTimeMs: 60000, IncludeDetails: true}, wait)
	case "badsig":
		bad := append([]byte(nil), sig.Blob...)
		bad[0] ^= 0xff
		fp.Signature = bad
		s.req("fingerprint-badsig", common.CheckFingerprint, fp, wait)
		s.req("getdata-after-badsig", common.GetData, common.DataRequestOptions{CacheTimeMs: 60000, IncludeDetails: true}, wait)
	case "happy", "actions":
		raw := s.req("fingerprint", common.CheckFingerprint, fp, 10*time.Second)
		var resp common.AgentResponse
		if err := cbor.Unmarshal(raw, &resp); err == nil && resp.Fingerprint != nil {
			tr.event("hub", "fingerprint-decoded", nil, map[string]any{"fingerprint": resp.Fingerprint})
		}
		s.req("getdata-details", common.GetData, common.DataRequestOptions{CacheTimeMs: 60000, IncludeDetails: true}, 20*time.Second)
		s.req("getdata-nodetails", common.GetData, common.DataRequestOptions{CacheTimeMs: 60000, IncludeDetails: false}, 20*time.Second)
		s.req("getdata-realtime1s", common.GetData, common.DataRequestOptions{CacheTimeMs: 1000, IncludeDetails: true}, 20*time.Second)
		// request with no Data field at all
		s.next++
		id := s.next
		b, _ := cbor.Marshal(map[uint8]any{0: uint8(common.GetData), 2: id})
		tr.event("hub->agent", "cbor", b, map[string]any{"label": "getdata-nodata"})
		tr.save("req-getdata-nodata.cbor", b)
		_ = c.WriteMessage(gws.OpcodeBinary, b)
		s.await("getdata-nodata", 20*time.Second)
		// ping
		_ = c.WritePing([]byte("hubping"))
		time.Sleep(500 * time.Millisecond)
		if scenario == "actions" {
			s.req("act-GetContainerLogs", common.GetContainerLogs, common.ContainerLogsRequest{ContainerID: "abcdef123456"}, wait)
			s.req("act-GetContainerInfo", common.GetContainerInfo, common.ContainerInfoRequest{ContainerID: "abcdef123456"}, wait)
			s.req("act-GetSmartData", common.GetSmartData, nil, wait)
			s.req("act-GetSystemdInfo", common.GetSystemdInfo, common.SystemdInfoRequest{ServiceName: "x.service"}, wait)
			s.req("act-GetZfsData", common.GetZfsData, common.ZfsDataRequest{}, wait)
			s.req("act-SyncNetworkMonitors", common.SyncNetworkMonitors, map[uint8]any{}, wait)
			s.req("act-GetPackageUpdates", common.GetPackageUpdates, nil, wait)
			s.req("act-GetSystemdLogs", common.GetSystemdLogs, common.SystemdLogsRequest{ServiceName: "x.service"}, wait)
			s.req("act-unknown99", 99, nil, wait)
		}
	}
	time.Sleep(500 * time.Millisecond)
	_ = c.WriteClose(1000, nil)
}

// ---------------------------------------------------------------- ssh helpers

func sshClientConfig(signer ssh.Signer, version string) *ssh.ClientConfig {
	return &ssh.ClientConfig{
		User: "u",
		Auth: []ssh.AuthMethod{ssh.PublicKeys(signer)},
		Config: ssh.Config{
			Ciphers:      common.DefaultCiphers,
			KeyExchanges: common.DefaultKeyExchanges,
			MACs:         common.DefaultMACs,
		},
		HostKeyCallback: ssh.InsecureIgnoreHostKey(),
		ClientVersion:   "SSH-2.0-beszel_" + version,
		Timeout:         4 * time.Second,
	}
}

func sshClient(args []string) {
	fs := flag.NewFlagSet("sshclient", flag.ExitOnError)
	addr := fs.String("addr", "127.0.0.1:45876", "agent addr")
	keyPath := fs.String("key", "", "hub private key")
	hubVer := fs.String("hubversion", "0.21.2", "version advertised in SSH client banner")
	mode := fs.String("mode", "request", "request (HubRequest CBOR) | legacy (no stdin data, close stdin) | raw (send -hex)")
	cache := fs.Uint("cache", 60000, "CacheTimeMs")
	details := fs.Bool("details", true, "IncludeDetails")
	action := fs.Uint("action", 0, "action for mode=request")
	rawHex := fs.String("hex", "", "hex bytes to send for mode=raw")
	out := fs.String("out", "./out", "output dir")
	name := fs.String("name", "ssh", "transcript name")
	_ = fs.Parse(args)
	tr := newTranscript(*out, *name)
	conn, err := net.DialTimeout("tcp", *addr, 4*time.Second)
	if err != nil {
		log.Fatal(err)
	}
	sc, chans, reqs, err := ssh.NewClientConn(conn, *addr, sshClientConfig(loadSigner(*keyPath), *hubVer))
	if err != nil {
		log.Fatal("ssh handshake: ", err)
	}
	tr.event("agent->hub", "ssh-server-version", nil, map[string]any{"server_version": string(sc.ServerVersion()), "client_version": string(sc.ClientVersion()), "user": sc.User()})
	client := ssh.NewClient(sc, chans, reqs)
	defer client.Close()
	sess, err := client.NewSession()
	if err != nil {
		log.Fatal(err)
	}
	stdout, _ := sess.StdoutPipe()
	stdin, _ := sess.StdinPipe()
	if err := sess.Shell(); err != nil {
		log.Fatal("shell: ", err)
	}
	var reqBytes []byte
	switch *mode {
	case "request":
		reqBytes, _ = cbor.Marshal(common.HubRequest[any]{Action: common.WebSocketAction(*action), Data: common.DataRequestOptions{CacheTimeMs: uint16(*cache), IncludeDetails: *details}})
	case "raw":
		reqBytes, _ = hex.DecodeString(*rawHex)
	}
	if len(reqBytes) > 0 {
		tr.event("hub->agent", "cbor", reqBytes, map[string]any{"channel": "session stdin (shell request)"})
		tr.save(*name+"-req.cbor", reqBytes)
		_, _ = stdin.Write(reqBytes)
	}
	_ = stdin.Close()
	resp, _ := io.ReadAll(stdout)
	waitErr := sess.Wait()
	kind := "cbor"
	if len(resp) > 0 && resp[0] == '{' {
		kind = "json"
	}
	tr.event("agent->hub", kind, resp, map[string]any{"exit": fmt.Sprint(waitErr)})
	tr.save(*name+"-resp.bin", resp)
}

func sshServer(args []string) {
	fs := flag.NewFlagSet("sshserver", flag.ExitOnError)
	listen := fs.String("listen", "127.0.0.1:45900", "listen")
	hubPub := fs.String("hubkey", "", "authorized_keys line of the hub")
	respFile := fs.String("combined", "", "CombinedData CBOR file used to build replies")
	out := fs.String("out", "./out", "output dir")
	name := fs.String("name", "sshserver", "transcript name")
	version := fs.String("version", "0.21.2", "agent version in server banner")
	idle := fs.Duration("lifetime", 150*time.Second, "exit after this long")
	_ = fs.Parse(args)
	tr := newTranscript(*out, *name)
	pk, _, _, _, err := ssh.ParseAuthorizedKey([]byte(*hubPub))
	if err != nil {
		log.Fatal("hubkey: ", err)
	}
	var cd system.CombinedData
	if *respFile != "" {
		b, err := os.ReadFile(*respFile)
		if err != nil {
			log.Fatal(err)
		}
		if err := cbor.Unmarshal(b, &cd); err != nil {
			log.Fatal(err)
		}
	}
	_, hostPriv, _ := ed25519.GenerateKey(nil)
	hostSigner, _ := ssh.NewSignerFromSigner(hostPriv)
	cfg := &ssh.ServerConfig{
		Config:        ssh.Config{KeyExchanges: common.DefaultKeyExchanges, MACs: common.DefaultMACs, Ciphers: common.DefaultCiphers},
		ServerVersion: "SSH-2.0-beszel_" + *version,
		PublicKeyCallback: func(conn ssh.ConnMetadata, key ssh.PublicKey) (*ssh.Permissions, error) {
			tr.event("hub->agent", "ssh-auth", nil, map[string]any{"user": conn.User(), "keytype": key.Type(), "client_version": string(conn.ClientVersion()), "accepted": bytes.Equal(key.Marshal(), pk.Marshal())})
			if bytes.Equal(key.Marshal(), pk.Marshal()) {
				return &ssh.Permissions{}, nil
			}
			return nil, errors.New("unauthorized key")
		},
	}
	cfg.AddHostKey(hostSigner)
	ln, err := net.Listen("tcp", *listen)
	if err != nil {
		log.Fatal(err)
	}
	go func() { time.Sleep(*idle); ln.Close() }()
	log.Printf("stub ssh agent on %s", *listen)
	for {
		nc, err := ln.Accept()
		if err != nil {
			return
		}
		go func() {
			sc, chans, reqs, err := ssh.NewServerConn(nc, cfg)
			if err != nil {
				tr.event("hub->agent", "ssh-handshake-fail", nil, map[string]any{"err": err.Error()})
				return
			}
			tr.event("hub->agent", "ssh-conn", nil, map[string]any{"user": sc.User(), "client_version": string(sc.ClientVersion())})
			go func() {
				for r := range reqs {
					tr.event("hub->agent", "ssh-global-request", r.Payload, map[string]any{"type": r.Type, "wantReply": r.WantReply})
					if r.WantReply {
						_ = r.Reply(false, nil)
					}
				}
			}()
			for nch := range chans {
				if nch.ChannelType() != "session" {
					_ = nch.Reject(ssh.UnknownChannelType, "no")
					continue
				}
				ch, creqs, _ := nch.Accept()
				go func() {
					var in bytes.Buffer
					for r := range creqs {
						tr.event("hub->agent", "ssh-channel-request", r.Payload, map[string]any{"type": r.Type, "wantReply": r.WantReply})
						ok := r.Type == "shell"
						if r.WantReply {
							_ = r.Reply(ok, nil)
						}
						if r.Type == "shell" {
							// read stdin until EOF (hub closes stdin after sending the request)
							_, _ = io.Copy(&in, ch)
							tr.event("hub->agent", "cbor", in.Bytes(), map[string]any{"channel": "session stdin"})
							var req common.HubRequest[cbor.RawMessage]
							resp := []byte{}
							if err := cbor.Unmarshal(in.Bytes(), &req); err == nil && in.Len() > 0 {
								tr.save(*name+"-req.cbor", in.Bytes())
								resp, _ = cbor.Marshal(common.AgentResponse{SystemData: &cd})
							} else {
								resp, _ = cbor.Marshal(&cd)
							}
							tr.event("agent->hub", "cbor", resp, nil)
							_, _ = ch.Write(resp)
							_, _ = ch.SendRequest("exit-status", false, ssh.Marshal(struct{ C uint32 }{0}))
							_ = ch.Close()
						}
					}
				}()
			}
		}()
	}
}
