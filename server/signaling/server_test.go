package main

import (
	"bytes"
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"io"
	"log/slog"
	"math/big"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

type testEnv struct {
	t     *testing.T
	cfg   Config
	store *Store
	srv   *Server
	http  *httptest.Server
	apns  *APNS
}

func writeTestAPNSKey(t *testing.T) string {
	t.Helper()
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	der, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatal(err)
	}
	path := filepath.Join(t.TempDir(), "AuthKey_TEST.p8")
	if err := os.WriteFile(path, pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: der}), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

func newTestEnv(t *testing.T, tweak func(*Config), withAPNS bool) *testEnv {
	t.Helper()
	cfg := Config{
		Addr: ":0", DataFile: filepath.Join(t.TempDir(), "signaling.json"),
		AllowInsecure: true, RoomTTL: time.Hour, MaxRooms: 100, RatePerMinute: 100000,
		TurnTTL: time.Hour,
	}
	if withAPNS {
		cfg.APNSKeyFile = writeTestAPNSKey(t)
		cfg.APNSKeyID = "KEY1234567"
		cfg.APNSTeamID = "TEAM123456"
		cfg.APNSTopic = "app.tether.test"
		cfg.APNSProduction = false
	}
	if tweak != nil {
		tweak(&cfg)
	}
	store, err := openStore(cfg.DataFile, cfg.RoomTTL, cfg.MaxRooms, time.Now)
	if err != nil {
		t.Fatal(err)
	}
	apns, err := newAPNS(cfg, time.Now)
	if err != nil {
		t.Fatal(err)
	}
	logger := slog.New(slog.NewTextHandler(io.Discard, nil))
	srv := newServer(cfg, store, apns, logger, time.Now)
	server := httptest.NewServer(srv.handler())
	t.Cleanup(func() {
		server.Close()
		srv.close()
	})
	return &testEnv{t: t, cfg: cfg, store: store, srv: srv, http: server, apns: apns}
}

func (e *testEnv) post(path string, body any) (int, map[string]any) {
	e.t.Helper()
	data, err := json.Marshal(body)
	if err != nil {
		e.t.Fatal(err)
	}
	request, err := http.NewRequest(http.MethodPost, e.http.URL+path, bytes.NewReader(data))
	if err != nil {
		e.t.Fatal(err)
	}
	request.Header.Set("Content-Type", "application/json")
	if !e.cfg.AllowInsecure && e.cfg.TrustProxy {
		request.Header.Set("X-Forwarded-Proto", "https")
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		e.t.Fatal(err)
	}
	defer response.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(response.Body).Decode(&out)
	return response.StatusCode, out
}

func (e *testEnv) register(room, secret, name string) int {
	e.t.Helper()
	status, _ := e.post("/v1/rooms", map[string]any{"room": room, "secret": secret, "gatewayName": name})
	return status
}

func (e *testEnv) mustRegister(room, secret, name string) {
	e.t.Helper()
	if status := e.register(room, secret, name); status != http.StatusCreated {
		e.t.Fatalf("register: status %d", status)
	}
}

func (e *testEnv) join(room, secret, role string) (int, map[string]any) {
	e.t.Helper()
	return e.post("/v1/rooms/join", map[string]any{"room": room, "secret": secret, "role": role})
}

func (e *testEnv) mustJoin(room, secret, role string) string {
	e.t.Helper()
	status, body := e.join(room, secret, role)
	if status != http.StatusOK {
		e.t.Fatalf("join: status %d body %v", status, body)
	}
	ticket, _ := body["ticket"].(string)
	if len(ticket) != 43 {
		e.t.Fatalf("ticket length %d", len(ticket))
	}
	if got, _ := body["expiresInMs"].(float64); got != 60000 {
		e.t.Fatalf("expiresInMs: %v", body["expiresInMs"])
	}
	if got, _ := body["roomExpiresAtMs"].(float64); got <= 0 {
		e.t.Fatalf("roomExpiresAtMs: %v", body["roomExpiresAtMs"])
	}
	return ticket
}

func (e *testEnv) dial(ticket string) *websocket.Conn {
	e.t.Helper()
	url := "ws" + strings.TrimPrefix(e.http.URL, "http") + "/v1/ws"
	headers := http.Header{}
	headers.Set("Authorization", "Bearer "+ticket)
	conn, response, err := websocket.DefaultDialer.Dial(url, headers)
	if err != nil {
		status := 0
		if response != nil {
			status = response.StatusCode
		}
		e.t.Fatalf("dial: %v (status %d)", err, status)
	}
	e.t.Cleanup(func() { _ = conn.Close() })
	return conn
}

func (e *testEnv) dialStatus(ticket string) int {
	e.t.Helper()
	url := "ws" + strings.TrimPrefix(e.http.URL, "http") + "/v1/ws"
	headers := http.Header{}
	headers.Set("Authorization", "Bearer "+ticket)
	conn, response, err := websocket.DefaultDialer.Dial(url, headers)
	if err == nil {
		_ = conn.Close()
		return http.StatusSwitchingProtocols
	}
	if response == nil {
		e.t.Fatalf("dial failed with no response: %v", err)
	}
	_ = response.Body.Close()
	return response.StatusCode
}

func readMessage(t *testing.T, conn *websocket.Conn) (int, []byte) {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(5 * time.Second))
	typ, data, err := conn.ReadMessage()
	if err != nil {
		t.Fatalf("read: %v", err)
	}
	return typ, data
}

func readEvent(t *testing.T, conn *websocket.Conn) map[string]any {
	t.Helper()
	typ, data := readMessage(t, conn)
	if typ != websocket.TextMessage {
		t.Fatalf("want a text event, got type %d (%d bytes)", typ, len(data))
	}
	var event map[string]any
	if err := json.Unmarshal(data, &event); err != nil {
		t.Fatalf("event is not JSON: %q", data)
	}
	return event
}

func expectEvent(t *testing.T, conn *websocket.Conn, wantType string) map[string]any {
	t.Helper()
	event := readEvent(t, conn)
	if event["t"] != wantType {
		t.Fatalf("want event %q, got %v", wantType, event)
	}
	return event
}

func expectPeer(t *testing.T, conn *websocket.Conn, wantState string) {
	t.Helper()
	event := expectEvent(t, conn, "peer")
	if event["state"] != wantState {
		t.Fatalf("want peer %q, got %v", wantState, event)
	}
}

func expectBinary(t *testing.T, conn *websocket.Conn, want []byte) {
	t.Helper()
	typ, data := readMessage(t, conn)
	if typ != websocket.BinaryMessage || !bytes.Equal(data, want) {
		t.Fatalf("want binary %q, got type %d %q", want, typ, data)
	}
}

func expectRawText(t *testing.T, conn *websocket.Conn, want string) {
	t.Helper()
	typ, data := readMessage(t, conn)
	if typ != websocket.TextMessage || string(data) != want {
		t.Fatalf("want text %q, got type %d %q", want, typ, data)
	}
}

func expectClose(t *testing.T, conn *websocket.Conn, wantCode int) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		_ = conn.SetReadDeadline(deadline)
		_, _, err := conn.ReadMessage()
		if err == nil {
			continue
		}
		var closeError *websocket.CloseError
		if errors.As(err, &closeError) && closeError.Code == wantCode {
			return
		}
		t.Fatalf("want close %d, got %v", wantCode, err)
	}
	t.Fatalf("no close %d arrived", wantCode)
}

func TestHealthHTTPSAndRateLimit(t *testing.T) {
	env := newTestEnv(t, nil, false)
	response, err := http.Get(env.http.URL + "/healthz")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	var health map[string]any
	if err := json.NewDecoder(response.Body).Decode(&health); err != nil {
		t.Fatal(err)
	}
	if response.StatusCode != http.StatusOK || health["ok"] != true || health["service"] != "tether-signaling" || health["version"] != serviceVersion {
		t.Fatalf("health: %d %v", response.StatusCode, health)
	}

	// Without TLS and with no trusted proxy, every API call is refused.
	strict := newTestEnv(t, func(cfg *Config) { cfg.AllowInsecure = false; cfg.TrustProxy = false }, false)
	room, secret := testPair(t)
	status, _ := httpPostJSON(strict.http.URL+"/v1/rooms", map[string]any{"room": room, "secret": secret, "gatewayName": "Phone"}, nil)
	if status != http.StatusForbidden {
		t.Fatalf("plain HTTP must be refused, got %d", status)
	}
	// Behind the TLS proxy, X-Forwarded-Proto: https is accepted.
	proxied := newTestEnv(t, func(cfg *Config) { cfg.AllowInsecure = false; cfg.TrustProxy = true }, false)
	headers := http.Header{"X-Forwarded-Proto": []string{"https"}}
	status, _ = httpPostJSON(proxied.http.URL+"/v1/rooms", map[string]any{"room": room, "secret": secret, "gatewayName": "Phone"}, headers)
	if status != http.StatusCreated {
		t.Fatalf("proxied HTTPS must be accepted, got %d", status)
	}
	status, _ = httpPostJSON(proxied.http.URL+"/v1/rooms", map[string]any{"room": room, "secret": secret, "gatewayName": "Phone"}, http.Header{})
	if status != http.StatusForbidden {
		t.Fatalf("proxied request without the proto header must be refused, got %d", status)
	}

	// Per-IP limit: the third call inside the same minute is refused.
	limited := newTestEnv(t, func(cfg *Config) { cfg.RatePerMinute = 2 }, false)
	probeRoom, probeSecret := testPair(t)
	for i := 0; i < 2; i++ {
		if status, _ := limited.join(probeRoom, probeSecret, "client"); status != http.StatusUnauthorized {
			t.Fatalf("call %d: status %d", i, status)
		}
	}
	if status, _ := limited.join(probeRoom, probeSecret, "client"); status != http.StatusTooManyRequests {
		t.Fatalf("rate limit: status %d", status)
	}
}

func httpPostJSON(url string, body any, headers http.Header) (int, map[string]any) {
	data, _ := json.Marshal(body)
	request, _ := http.NewRequest(http.MethodPost, url, bytes.NewReader(data))
	request.Header.Set("Content-Type", "application/json")
	for key, values := range headers {
		request.Header[key] = values
	}
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		return 0, nil
	}
	defer response.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(response.Body).Decode(&out)
	return response.StatusCode, out
}

func TestRegisterJoinRotateRenewPushAndTurn(t *testing.T) {
	env := newTestEnv(t, func(cfg *Config) {
		cfg.TurnSecret = "test-turn-secret"
		cfg.TurnURLs = []string{"turn:bridge.test:3478", "turns:bridge.test:5349"}
		cfg.StunURLs = []string{"stun:bridge.test:3478"}
	}, false)
	room, secret := testPair(t)

	if status := env.register("bad", secret, "Phone"); status != http.StatusBadRequest {
		t.Fatalf("bad room: %d", status)
	}
	if status := env.register(room, secret, "Phone"); status != http.StatusCreated {
		t.Fatalf("register: %d", status)
	}
	if status := env.register(room, secret, "Phone"); status != http.StatusConflict {
		t.Fatalf("duplicate: %d", status)
	}

	if status, _ := env.join(room, testBytes(t, 32), "client"); status != http.StatusUnauthorized {
		t.Fatalf("wrong secret: %d", status)
	}
	if status, _ := env.join(room, secret, "other"); status != http.StatusBadRequest {
		t.Fatalf("wrong role: %d", status)
	}
	ticket := env.mustJoin(room, secret, "gateway")

	// A ticket is single use.
	gateway := env.dial(ticket)
	hello := expectEvent(t, gateway, "hello")
	if hello["role"] != "gateway" {
		t.Fatalf("hello: %v", hello)
	}
	if status := env.dialStatus(ticket); status != http.StatusUnauthorized {
		t.Fatalf("reused ticket: %d", status)
	}
	if status := env.dialStatus("unknown-ticket"); status != http.StatusUnauthorized {
		t.Fatalf("unknown ticket: %d", status)
	}

	// Renew needs the current secret.
	if status, _ := env.post("/v1/rooms/renew", map[string]any{"room": room, "secret": testBytes(t, 32)}); status != http.StatusUnauthorized {
		t.Fatalf("renew wrong secret: %d", status)
	}
	if status, body := env.post("/v1/rooms/renew", map[string]any{"room": room, "secret": secret}); status != http.StatusOK {
		t.Fatalf("renew: %d", status)
	} else if got, _ := body["expiresAtMs"].(float64); got <= 0 {
		t.Fatalf("renew expiry: %v", body)
	}

	// Rotation revokes the old secret.
	newSecret := testBytes(t, 32)
	if status, body := env.post("/v1/rooms/rotate", map[string]any{"room": room, "secret": secret, "newSecret": newSecret}); status != http.StatusOK {
		t.Fatalf("rotate: %d", status)
	} else if got, _ := body["expiresAtMs"].(float64); got <= 0 {
		t.Fatalf("rotate expiry: %v", body)
	}
	if status, _ := env.join(room, secret, "client"); status != http.StatusUnauthorized {
		t.Fatalf("old secret after rotate: %d", status)
	}
	clientTicket := env.mustJoin(room, newSecret, "client")

	// A push token is metadata for the iOS client only.
	push := strings.Repeat("ab", 32)
	if status, _ := env.post("/v1/rooms/push", map[string]any{"room": room, "secret": newSecret, "role": "gateway", "token": push}); status != http.StatusBadRequest {
		t.Fatalf("gateway push token: %d", status)
	}
	if status, _ := env.post("/v1/rooms/push", map[string]any{"room": room, "secret": newSecret, "role": "client", "token": "abc"}); status != http.StatusBadRequest {
		t.Fatalf("bad push token: %d", status)
	}
	if status, _ := env.post("/v1/rooms/push", map[string]any{"room": room, "secret": newSecret, "role": "client", "token": push}); status != http.StatusOK {
		t.Fatalf("push token: %d", status)
	}
	roomMeta, ok := env.store.Get(room)
	if !ok || roomMeta.ClientPush != push {
		t.Fatalf("stored push metadata: %+v", roomMeta)
	}

	// TURN credentials follow coturn's REST HMAC-SHA1 formula.
	status, turn := env.post("/v1/turn", map[string]any{"room": room, "secret": newSecret})
	if status != http.StatusOK {
		t.Fatalf("turn: %d %v", status, turn)
	}
	username, _ := turn["username"].(string)
	password, _ := turn["password"].(string)
	if !strings.HasSuffix(username, ":"+room) {
		t.Fatalf("turn username: %q", username)
	}
	expiry := strings.SplitN(username, ":", 2)[0]
	if expiry == "" {
		t.Fatal("turn username has no expiry")
	}
	wantUser, wantPassword := turnCredentials(env.cfg.TurnSecret, room, time.Unix(parseInt64(t, expiry), 0).Add(-env.cfg.TurnTTL), env.cfg.TurnTTL)
	if username != wantUser || password != wantPassword {
		t.Fatalf("turn credentials: got %s/%s, want %s/%s", username, password, wantUser, wantPassword)
	}
	urls, _ := turn["urls"].([]any)
	if len(urls) != 3 {
		t.Fatalf("turn urls: %v", turn["urls"])
	}
	if ttl, _ := turn["ttlSeconds"].(float64); ttl != 3600 {
		t.Fatalf("turn ttl: %v", turn["ttlSeconds"])
	}
	if status, _ := env.post("/v1/turn", map[string]any{"room": room, "secret": testBytes(t, 32)}); status != http.StatusUnauthorized {
		t.Fatalf("turn wrong secret: %d", status)
	}

	client := env.dial(clientTicket)
	clientHello := expectEvent(t, client, "hello")
	if clientHello["role"] != "client" {
		t.Fatalf("client hello: %v", clientHello)
	}
}

func parseInt64(t *testing.T, s string) int64 {
	t.Helper()
	var value int64
	for i := 0; i < len(s); i++ {
		if s[i] < '0' || s[i] > '9' {
			t.Fatalf("not a number: %q", s)
		}
		value = value*10 + int64(s[i]-'0')
	}
	return value
}

func TestTurnUnconfigured(t *testing.T) {
	env := newTestEnv(t, nil, false)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	status, _ := env.post("/v1/turn", map[string]any{"room": room, "secret": secret})
	if status != http.StatusServiceUnavailable {
		t.Fatalf("turn without config: %d", status)
	}
}

func TestRelayEventsNoBufferingAndNoContentStored(t *testing.T) {
	env := newTestEnv(t, nil, false)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	gatewayTicket := env.mustJoin(room, secret, "gateway")
	clientTicket := env.mustJoin(room, secret, "client")
	gateway := env.dial(gatewayTicket)
	if hello := expectEvent(t, gateway, "hello"); hello["role"] != "gateway" {
		t.Fatalf("gateway hello: %v", hello)
	}

	// No client is attached: this frame is dropped, not queued.
	if err := gateway.WriteMessage(websocket.BinaryMessage, []byte("dropped-before-client")); err != nil {
		t.Fatal(err)
	}
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"ping"}`)); err != nil {
		t.Fatal(err)
	}
	expectEvent(t, gateway, "pong")

	client := env.dial(clientTicket)
	if hello := expectEvent(t, client, "hello"); hello["role"] != "client" {
		t.Fatalf("client hello: %v", hello)
	}
	expectPeer(t, client, "joined")
	expectPeer(t, gateway, "joined")

	// Nothing from before the client joined is delivered: the next text is the pong.
	if err := client.WriteMessage(websocket.TextMessage, []byte(`{"t":"ping"}`)); err != nil {
		t.Fatal(err)
	}
	expectEvent(t, client, "pong")

	// Binary records pass byte-for-byte in both directions.
	up := []byte{0x00, 0x11, 0x22, 0x33, 0xff}
	if err := client.WriteMessage(websocket.BinaryMessage, up); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, gateway, up)
	down := []byte{0x10, 0x99, 0x00, 0x42}
	if err := gateway.WriteMessage(websocket.BinaryMessage, down); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, client, down)

	// Text that is not a server control is relayed unchanged (WebRTC signaling).
	offer := `{"t":"offer","sdp":"v=0 private-sms-marker","extra":{"a":1}}`
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(offer)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, client, offer)
	opaque := `not JSON at all private-talk-marker`
	if err := client.WriteMessage(websocket.TextMessage, []byte(opaque)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, gateway, opaque)

	// A binary record at the maximum size still passes.
	large := bytes.Repeat([]byte{0x5a}, maxBinaryBytes)
	if err := client.WriteMessage(websocket.BinaryMessage, large); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, gateway, large)

	// The server's own store must not contain relayed content.
	raw, err := os.ReadFile(env.cfg.DataFile)
	if err != nil {
		t.Fatal(err)
	}
	for _, marker := range []string{"private-sms-marker", "private-talk-marker", "dropped-before-client"} {
		if strings.Contains(string(raw), marker) {
			t.Fatalf("the store holds relayed content %q", marker)
		}
	}
	if strings.Contains(string(raw), secret) {
		t.Fatal("the store holds the room secret in plain text")
	}

	// A client that leaves tells the gateway; frames are dropped while it is gone.
	if err := client.Close(); err != nil {
		t.Fatal(err)
	}
	expectPeer(t, gateway, "left")
	if err := gateway.WriteMessage(websocket.BinaryMessage, []byte("dropped-while-away")); err != nil {
		t.Fatal(err)
	}
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"ping"}`)); err != nil {
		t.Fatal(err)
	}
	expectEvent(t, gateway, "pong")

	// A reconnecting client gets a new session, not the old buffered frames.
	secondTicket := env.mustJoin(room, secret, "client")
	second := env.dial(secondTicket)
	expectEvent(t, second, "hello")
	expectPeer(t, second, "joined")
	expectPeer(t, gateway, "joined")
	if err := second.WriteMessage(websocket.TextMessage, []byte(`{"t":"ping"}`)); err != nil {
		t.Fatal(err)
	}
	expectEvent(t, second, "pong")
}

func TestRtcSignalingIsRelayedOpaqueAndNeverStored(t *testing.T) {
	env := newTestEnv(t, nil, false)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	gateway := env.dial(env.mustJoin(room, secret, "gateway"))
	expectEvent(t, gateway, "hello")
	client := env.dial(env.mustJoin(room, secret, "client"))
	expectEvent(t, client, "hello")
	// Both sides learn the room is complete before any signaling frame is relayed.
	expectPeer(t, client, "joined")
	expectPeer(t, gateway, "joined")

	// The exact shapes of tether-rtc/1 (protocol/REMOTE.md §6): an offer, a candidate, the
	// gateway's one path decision. The server must not parse, rewrite or keep any of them.
	offer := `{"kind":"offer","sdp":"v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n","t":"rtc","v":1}`
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(offer)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, client, offer)

	candidate := `{"candidate":"candidate:1 1 udp 2113937151 192.0.2.10 51234 typ host generation 0","kind":"ice","mid":"0","t":"rtc","v":1}`
	if err := client.WriteMessage(websocket.TextMessage, []byte(candidate)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, gateway, candidate)

	answer := `{"kind":"answer","sdp":"v=0\r\ns=-\r\nm=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\n","t":"rtc","v":1}`
	if err := client.WriteMessage(websocket.TextMessage, []byte(answer)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, gateway, answer)

	use := `{"kind":"use","path":"dc","t":"rtc","v":1}`
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(use)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, client, use)

	// A signaling frame at the text limit passes; one byte over it closes the socket with 1009.
	limit := maxTextBytes
	frame := `{"kind":"offer","sdp":"` + strings.Repeat("a", limit-30) + `","t":"rtc","v":1}`
	if len(frame) > limit {
		frame = frame[:limit]
	}
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(frame)); err != nil {
		t.Fatal(err)
	}
	if _, _, err := client.ReadMessage(); err != nil {
		t.Fatalf("a signaling frame at the limit was refused: %v", err)
	}

	// Nothing of the negotiation is in the room store.
	raw, err := os.ReadFile(env.cfg.DataFile)
	if err != nil {
		t.Fatal(err)
	}
	for _, marker := range []string{"webrtc-datachannel", "candidate:1 1 udp", "192.0.2.10", "2113937151"} {
		if strings.Contains(string(raw), marker) {
			t.Fatalf("the store holds WebRTC signaling %q", marker)
		}
	}
}

func TestReplacingAPeerAndOversizeText(t *testing.T) {
	env := newTestEnv(t, nil, false)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	gateway := env.dial(env.mustJoin(room, secret, "gateway"))
	expectEvent(t, gateway, "hello")
	client := env.dial(env.mustJoin(room, secret, "client"))
	expectEvent(t, client, "hello")
	expectPeer(t, client, "joined")
	expectPeer(t, gateway, "joined")

	// A second gateway replaces the first one.
	gatewayTwo := env.dial(env.mustJoin(room, secret, "gateway"))
	expectClose(t, gateway, 4001)
	if hello := expectEvent(t, gatewayTwo, "hello"); hello["role"] != "gateway" {
		t.Fatalf("second gateway hello: %v", hello)
	}
	expectPeer(t, gatewayTwo, "joined")
	expectPeer(t, client, "joined")

	if err := gatewayTwo.WriteMessage(websocket.BinaryMessage, []byte("after-replace")); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, client, []byte("after-replace"))

	// A text frame over 16 KiB closes with 1009.
	tooBig := bytes.Repeat([]byte("a"), maxTextBytes+1)
	if err := gatewayTwo.WriteMessage(websocket.TextMessage, tooBig); err != nil {
		t.Fatal(err)
	}
	expectClose(t, gatewayTwo, 1009)
}

// --- APNs ---------------------------------------------------------------

type capturedAPNS struct {
	mu       sync.Mutex
	requests []*http.Request
	bodies   []string
	status   int
}

func (f *capturedAPNS) RoundTrip(request *http.Request) (*http.Response, error) {
	body, _ := io.ReadAll(request.Body)
	_ = request.Body.Close()
	f.mu.Lock()
	f.requests = append(f.requests, request.Clone(context.Background()))
	f.bodies = append(f.bodies, string(body))
	f.mu.Unlock()
	status := f.status
	if status == 0 {
		status = http.StatusOK
	}
	return &http.Response{
		StatusCode: status, Status: http.StatusText(status), Header: http.Header{},
		Body: io.NopCloser(strings.NewReader("")), Request: request,
	}, nil
}

func (f *capturedAPNS) count() int {
	f.mu.Lock()
	defer f.mu.Unlock()
	return len(f.requests)
}

func TestAPNSProviderTokenAndPayload(t *testing.T) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		t.Fatal(err)
	}
	fixed := time.Unix(1700000000, 0)
	apns := &APNS{
		key: key, keyID: "KEY1234567", teamID: "TEAM123456", topic: "app.tether.test.voip",
		host: "https://api.sandbox.push.apple.com", client: http.DefaultClient,
		now: func() time.Time { return fixed }, wakeAge: 50 * time.Minute,
	}
	token, err := apns.apnsJWT()
	if err != nil {
		t.Fatal(err)
	}
	parts := strings.Split(token, ".")
	if len(parts) != 3 {
		t.Fatalf("JWT parts: %d", len(parts))
	}
	headerBytes, err := base64.RawURLEncoding.DecodeString(parts[0])
	if err != nil {
		t.Fatal(err)
	}
	var header map[string]any
	if err := json.Unmarshal(headerBytes, &header); err != nil {
		t.Fatal(err)
	}
	if header["alg"] != "ES256" || header["kid"] != "KEY1234567" {
		t.Fatalf("JWT header: %v", header)
	}
	claimBytes, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil {
		t.Fatal(err)
	}
	var claims map[string]any
	if err := json.Unmarshal(claimBytes, &claims); err != nil {
		t.Fatal(err)
	}
	if claims["iss"] != "TEAM123456" || claims["iat"] != float64(fixed.Unix()) {
		t.Fatalf("JWT claims: %v", claims)
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || len(signature) != 64 {
		t.Fatalf("JWT signature length: %d %v", len(signature), err)
	}
	digest := sha256.Sum256([]byte(parts[0] + "." + parts[1]))
	r := new(big.Int).SetBytes(signature[:32])
	s := new(big.Int).SetBytes(signature[32:])
	if !ecdsa.Verify(&key.PublicKey, digest[:], r, s) {
		t.Fatal("the APNs JWT signature does not verify")
	}

	// The same token is reused for a moment (APNs allows one per 20 minutes at least).
	again, err := apns.apnsJWT()
	if err != nil || again != token {
		t.Fatalf("the APNs token was not cached: %v", err)
	}

	room, _ := testPair(t)
	payload := string(apnsPayload(room))
	if payload != `{"aps":{"content-available":1},"tether":{"room":"`+room+`"}}` {
		t.Fatalf("payload: %s", payload)
	}

	// A bad key file is rejected when the server opens it.
	badPath := filepath.Join(t.TempDir(), "bad.p8")
	if err := os.WriteFile(badPath, []byte("not a pem"), 0o600); err != nil {
		t.Fatal(err)
	}
	cfg := Config{APNSKeyFile: badPath, APNSKeyID: "k", APNSTeamID: "t", APNSTopic: "app"}
	if _, err := newAPNS(cfg, time.Now); err == nil {
		t.Fatal("a non-PEM APNs key was accepted")
	}
}

func TestWakeOnlyWhenClientOfflineAndRateLimited(t *testing.T) {
	env := newTestEnv(t, nil, true)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	pushToken := strings.Repeat("ab", 32)
	if status, _ := env.post("/v1/rooms/push", map[string]any{"room": room, "secret": secret, "role": "client", "token": pushToken}); status != http.StatusOK {
		t.Fatalf("push token: %d", status)
	}
	fake := &capturedAPNS{}
	env.apns.client = &http.Client{Transport: fake}

	gateway := env.dial(env.mustJoin(room, secret, "gateway"))
	expectEvent(t, gateway, "hello")

	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	wake := expectEvent(t, gateway, "wake")
	if wake["pushed"] != true {
		t.Fatalf("wake while client offline: %v", wake)
	}
	if fake.count() != 1 {
		t.Fatalf("push requests: %d", fake.count())
	}
	fake.mu.Lock()
	request, body := fake.requests[0], fake.bodies[0]
	fake.mu.Unlock()
	if request.Method != http.MethodPost || request.URL.String() != "https://api.sandbox.push.apple.com/3/device/"+pushToken {
		t.Fatalf("push request: %s %s", request.Method, request.URL)
	}
	if request.Header.Get("apns-topic") != "app.tether.test.voip" || request.Header.Get("apns-push-type") != "voip" || request.Header.Get("apns-priority") != "10" {
		t.Fatalf("push headers: %v", request.Header)
	}
	if !strings.HasPrefix(request.Header.Get("authorization"), "bearer ") {
		t.Fatalf("push authorization header: %q", request.Header.Get("authorization"))
	}
	if body != `{"aps":{"content-available":1},"tether":{"room":"`+room+`"}}` {
		t.Fatalf("push body: %s", body)
	}
	if strings.Contains(strings.ToLower(body), "sms") || strings.Contains(strings.ToLower(body), "audio") {
		t.Fatalf("the push carries content: %s", body)
	}

	// A second wake within 10 s is not pushed again.
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	wake = expectEvent(t, gateway, "wake")
	if wake["pushed"] != false || wake["reason"] != "rate limited" || fake.count() != 1 {
		t.Fatalf("second wake: %v count=%d", wake, fake.count())
	}

	// With the client online no push is sent either.
	client := env.dial(env.mustJoin(room, secret, "client"))
	expectEvent(t, client, "hello")
	expectPeer(t, client, "joined")
	expectPeer(t, gateway, "joined")
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	wake = expectEvent(t, gateway, "wake")
	if wake["pushed"] != false || wake["reason"] != "client online" || fake.count() != 1 {
		t.Fatalf("wake with client online: %v count=%d", wake, fake.count())
	}
}

func TestWakeWithoutAPNSOrPushToken(t *testing.T) {
	env := newTestEnv(t, nil, false)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	gateway := env.dial(env.mustJoin(room, secret, "gateway"))
	expectEvent(t, gateway, "hello")
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	wake := expectEvent(t, gateway, "wake")
	if wake["pushed"] != false || wake["reason"] != "apns not configured" {
		t.Fatalf("wake without APNs: %v", wake)
	}

	withAPNS := newTestEnv(t, nil, true)
	room2, secret2 := testPair(t)
	withAPNS.mustRegister(room2, secret2, "Phone")
	fake := &capturedAPNS{}
	withAPNS.apns.client = &http.Client{Transport: fake}
	gateway2 := withAPNS.dial(withAPNS.mustJoin(room2, secret2, "gateway"))
	expectEvent(t, gateway2, "hello")
	if err := gateway2.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	wake = expectEvent(t, gateway2, "wake")
	if wake["pushed"] != false || wake["reason"] != "no client push token" || fake.count() != 0 {
		t.Fatalf("wake without a push token: %v count=%d", wake, fake.count())
	}
}

func TestAPNSPushFailureIsReported(t *testing.T) {
	env := newTestEnv(t, nil, true)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	pushToken := strings.Repeat("cd", 32)
	if status, _ := env.post("/v1/rooms/push", map[string]any{"room": room, "secret": secret, "role": "client", "token": pushToken}); status != http.StatusOK {
		t.Fatalf("push token: %d", status)
	}
	fake := &capturedAPNS{status: http.StatusBadRequest}
	env.apns.client = &http.Client{Transport: fake}
	gateway := env.dial(env.mustJoin(room, secret, "gateway"))
	expectEvent(t, gateway, "hello")
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	wake := expectEvent(t, gateway, "wake")
	if wake["pushed"] != false || wake["reason"] != "push failed" || fake.count() != 1 {
		t.Fatalf("failed push: %v count=%d", wake, fake.count())
	}
}
