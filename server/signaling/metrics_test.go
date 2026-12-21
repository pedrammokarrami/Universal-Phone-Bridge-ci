package main

import (
	"bytes"
	"crypto/hmac"
	"crypto/sha1"
	"encoding/base64"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
)

// syncBuffer is a log sink the server goroutines may write together.
type syncBuffer struct {
	mu sync.Mutex
	b  bytes.Buffer
}

func (s *syncBuffer) Write(p []byte) (int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.Write(p)
}

func (s *syncBuffer) String() string {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.b.String()
}

// newLoggedEnv is newTestEnv with a logger the test can read back.
func newLoggedEnv(t *testing.T, logs io.Writer, tweak func(*Config), withAPNS bool) *testEnv {
	t.Helper()
	if logs == nil {
		logs = io.Discard
	}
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
	logger := slog.New(slog.NewTextHandler(logs, &slog.HandlerOptions{Level: slog.LevelInfo}))
	srv := newServer(cfg, store, apns, logger, time.Now)
	server := httptest.NewServer(srv.handler())
	t.Cleanup(func() {
		server.Close()
		srv.close()
	})
	return &testEnv{t: t, cfg: cfg, store: store, srv: srv, http: server, apns: apns}
}

func parseMetrics(t *testing.T, body string) map[string]float64 {
	t.Helper()
	out := map[string]float64{}
	for _, line := range strings.Split(body, "\n") {
		line = strings.TrimSpace(line)
		if line == "" || strings.HasPrefix(line, "#") {
			continue
		}
		name, value, ok := strings.Cut(line, " ")
		if !ok {
			t.Fatalf("bad metric line %q", line)
		}
		v, err := strconv.ParseFloat(strings.TrimSpace(value), 64)
		if err != nil {
			t.Fatalf("bad metric value %q: %v", line, err)
		}
		out[name] = v
	}
	return out
}

func scrapeMetrics(t *testing.T, env *testEnv) (string, map[string]float64) {
	t.Helper()
	response, err := http.Get(env.http.URL + "/metrics")
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	data, err := io.ReadAll(response.Body)
	if err != nil {
		t.Fatal(err)
	}
	if response.StatusCode != http.StatusOK {
		t.Fatalf("metrics: status %d", response.StatusCode)
	}
	if got := response.Header.Get("Content-Type"); !strings.HasPrefix(got, "text/plain") {
		t.Fatalf("metrics content type: %q", got)
	}
	body := string(data)
	return body, parseMetrics(t, body)
}

// TestLogsAndMetricsCarryNoSecretsOrContent: every log line and the metrics scrape carry fixed names and
// counts. Relayed records, the WebRTC offer with its SDP, the room secret and the tickets never appear.
func TestLogsAndMetricsCarryNoSecretsOrContent(t *testing.T) {
	buf := &syncBuffer{}
	env := newLoggedEnv(t, buf, nil, false)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	gatewayTicket := env.mustJoin(room, secret, "gateway")
	clientTicket := env.mustJoin(room, secret, "client")
	gateway := env.dial(gatewayTicket)
	expectEvent(t, gateway, "hello")
	client := env.dial(clientTicket)
	expectEvent(t, client, "hello")
	expectPeer(t, client, "joined")
	expectPeer(t, gateway, "joined")

	sms := "private-sms-marker"
	if err := client.WriteMessage(websocket.BinaryMessage, []byte(sms)); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, gateway, []byte(sms))
	offer := `{"t":"rtc","v":1,"kind":"offer","sdp":"v=0 private-sdp-marker"}`
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(offer)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, client, offer)
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	expectEvent(t, gateway, "wake")
	if status, _ := env.join(room, testBytes(t, 32), "client"); status != http.StatusUnauthorized {
		t.Fatalf("wrong secret: %d", status)
	}

	metricsBody, values := scrapeMetrics(t, env)
	if values["tether_ws_connections_opened_total"] != 2 {
		t.Fatalf("ws opened: %v", values["tether_ws_connections_opened_total"])
	}
	if values["tether_ws_frames_in_total"] < 3 || values["tether_ws_frames_out_total"] < 5 {
		t.Fatalf("frames not counted: %v", values)
	}
	if values[`tether_http_requests_total{route="/v1/rooms/join",method="POST",status="401"}`] != 1 {
		t.Fatalf("the failed join was not counted: %v", values)
	}
	if values["tether_auth_failures_total"] != 1 {
		t.Fatalf("auth failures: %v", values["tether_auth_failures_total"])
	}

	if err := client.Close(); err != nil {
		t.Fatal(err)
	}
	expectPeer(t, gateway, "left")
	deadline := time.Now().Add(3 * time.Second)
	for time.Now().Before(deadline) && !strings.Contains(buf.String(), `msg="ws closed"`) {
		time.Sleep(10 * time.Millisecond)
	}
	logs := buf.String()
	for _, want := range []string{
		`msg=http`, `route=/v1/rooms/join`, `route=/v1/ws`, `route=/metrics`,
		`msg="ws open"`, `msg="ws closed"`, `msg=wake`, `role=gateway`, `role=client`,
	} {
		if !strings.Contains(logs, want) {
			t.Fatalf("the logs have no %q:\n%s", want, logs)
		}
	}
	for name, text := range map[string]string{
		"room secret": secret, "gateway ticket": gatewayTicket, "client ticket": clientTicket,
		"relayed record": sms, "SDP": "private-sdp-marker", "SDP prefix": "v=0",
	} {
		if strings.Contains(logs, text) {
			t.Fatalf("the logs hold the %s (%q):\n%s", name, text, logs)
		}
	}
	for _, forbidden := range []string{"Authorization", "Bearer"} {
		if strings.Contains(logs, forbidden) {
			t.Fatalf("the logs hold %q:\n%s", forbidden, logs)
		}
	}
	for name, text := range map[string]string{
		"room": room, "secret": secret, "gateway ticket": gatewayTicket, "client ticket": clientTicket,
		"relayed record": sms, "SDP": "private-sdp-marker",
	} {
		if strings.Contains(metricsBody, text) {
			t.Fatalf("the metrics hold the %s (%q):\n%s", name, text, metricsBody)
		}
	}
	if !strings.Contains(logs, room) {
		t.Fatalf("expected the room id on the ws lines:\n%s", logs)
	}
}

// TestMetricsCountDroppedRateLimitedWakeAndTurn: the counters move for dropped frames, rate limits, each wake
// outcome and issued TURN credentials.
func TestMetricsCountDroppedRateLimitedWakeAndTurn(t *testing.T) {
	env := newLoggedEnv(t, nil, func(cfg *Config) {
		cfg.TurnSecret = "turn-secret-for-tests"
		cfg.TurnURLs = []string{"turn:bridge.test:3478"}
		// The budget covers register, push token, both joins, both WebSocket dials (each counts once), TURN and
		// the last join that is refused; the WebSocket upgrade checks the same per-address limiter.
		cfg.RatePerMinute = 7
	}, true)
	room, secret := testPair(t)
	env.mustRegister(room, secret, "Phone")
	pushToken := strings.Repeat("ab", 32)
	if status, _ := env.post("/v1/rooms/push", map[string]any{"room": room, "secret": secret, "role": "client", "token": pushToken}); status != http.StatusOK {
		t.Fatalf("push token: %d", status)
	}
	gateway := env.dial(env.mustJoin(room, secret, "gateway"))
	expectEvent(t, gateway, "hello")

	// No client attached: the frame is dropped, not queued.
	if err := gateway.WriteMessage(websocket.BinaryMessage, []byte("dropped-before-client")); err != nil {
		t.Fatal(err)
	}
	fake := &capturedAPNS{}
	env.apns.client = &http.Client{Transport: fake}
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	if wake := expectEvent(t, gateway, "wake"); wake["pushed"] != true {
		t.Fatalf("first wake: %v", wake)
	}
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	if wake := expectEvent(t, gateway, "wake"); wake["pushed"] != false || wake["reason"] != "rate limited" {
		t.Fatalf("second wake: %v", wake)
	}
	client := env.dial(env.mustJoin(room, secret, "client"))
	expectEvent(t, client, "hello")
	expectPeer(t, client, "joined")
	expectPeer(t, gateway, "joined")
	if err := gateway.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	if wake := expectEvent(t, gateway, "wake"); wake["pushed"] != false || wake["reason"] != "client online" {
		t.Fatalf("third wake: %v", wake)
	}
	if status, turn := env.post("/v1/turn", map[string]any{"room": room, "secret": secret}); status != http.StatusOK {
		t.Fatalf("turn: %d %v", status, turn)
	}
	if status, _ := env.join(room, secret, "client"); status != http.StatusTooManyRequests {
		t.Fatalf("rate limit: %d", status)
	}

	body, values := scrapeMetrics(t, env)
	if values["tether_ws_dropped_no_peer_total"] != 1 {
		t.Fatalf("dropped without a peer: %v", values["tether_ws_dropped_no_peer_total"])
	}
	if values["tether_wakes_total"] != 1 || values["tether_wakes_skipped_total"] != 2 || values["tether_wakes_failed_total"] != 0 {
		t.Fatalf("wake results: %v", values)
	}
	if values["tether_turn_credentials_issued_total"] != 1 {
		t.Fatalf("turn credentials: %v", values["tether_turn_credentials_issued_total"])
	}
	if values["tether_rate_limited_total"] != 1 {
		t.Fatalf("rate limited: %v", values["tether_rate_limited_total"])
	}
	if values[`tether_http_requests_total{route="/v1/rooms/join",method="POST",status="429"}`] != 1 {
		t.Fatalf("the rate limited join was not counted: %v", values)
	}
	if values["tether_ws_connections_open"] != 2 || values["tether_ws_connections_opened_total"] != 2 {
		t.Fatalf("ws gauge: %v", values)
	}
	if strings.Contains(body, room) || strings.Contains(body, secret) || strings.Contains(body, pushToken) {
		t.Fatalf("the metrics hold a room, a secret or a push token:\n%s", body)
	}

	// A failed push is counted as a failed wake.
	failing := newLoggedEnv(t, nil, nil, true)
	room2, secret2 := testPair(t)
	failing.mustRegister(room2, secret2, "Phone")
	if status, _ := failing.post("/v1/rooms/push", map[string]any{"room": room2, "secret": secret2, "role": "client", "token": pushToken}); status != http.StatusOK {
		t.Fatalf("push token: %d", status)
	}
	failing.apns.client = &http.Client{Transport: &capturedAPNS{status: http.StatusBadRequest}}
	gateway2 := failing.dial(failing.mustJoin(room2, secret2, "gateway"))
	expectEvent(t, gateway2, "hello")
	if err := gateway2.WriteMessage(websocket.TextMessage, []byte(`{"t":"wake"}`)); err != nil {
		t.Fatal(err)
	}
	if wake := expectEvent(t, gateway2, "wake"); wake["pushed"] != false || wake["reason"] != "push failed" {
		t.Fatalf("failed wake: %v", wake)
	}
	_, failed := scrapeMetrics(t, failing)
	if failed["tether_wakes_failed_total"] != 1 || failed["tether_wakes_total"] != 0 {
		t.Fatalf("failed push not counted: %v", failed)
	}
}

// TestRoomsAreIsolated: two rooms share one server and one store, and nothing crosses between them.
func TestRoomsAreIsolated(t *testing.T) {
	env := newTestEnv(t, nil, false)
	roomA, secretA := testPair(t)
	roomB, secretB := testPair(t)
	env.mustRegister(roomA, secretA, "Phone A")
	env.mustRegister(roomB, secretB, "Phone B")
	aGateway := env.dial(env.mustJoin(roomA, secretA, "gateway"))
	expectEvent(t, aGateway, "hello")
	aClient := env.dial(env.mustJoin(roomA, secretA, "client"))
	expectEvent(t, aClient, "hello")
	expectPeer(t, aClient, "joined")
	expectPeer(t, aGateway, "joined")
	bGateway := env.dial(env.mustJoin(roomB, secretB, "gateway"))
	expectEvent(t, bGateway, "hello")
	bClient := env.dial(env.mustJoin(roomB, secretB, "client"))
	expectEvent(t, bClient, "hello")
	expectPeer(t, bClient, "joined")
	expectPeer(t, bGateway, "joined")

	// The room A secret cannot join room B, and the room B secret cannot join room A.
	if status, _ := env.join(roomB, secretA, "client"); status != http.StatusUnauthorized {
		t.Fatalf("room A's secret joined room B: %d", status)
	}
	if status, _ := env.join(roomA, secretB, "client"); status != http.StatusUnauthorized {
		t.Fatalf("room B's secret joined room A: %d", status)
	}

	if err := aGateway.WriteMessage(websocket.BinaryMessage, []byte("for-a")); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, aClient, []byte("for-a"))
	if err := bGateway.WriteMessage(websocket.BinaryMessage, []byte("for-b")); err != nil {
		t.Fatal(err)
	}
	expectBinary(t, bClient, []byte("for-b"))
	if err := aClient.WriteMessage(websocket.TextMessage, []byte(`{"t":"rtc","v":1,"kind":"offer","sdp":"room-a-only"}`)); err != nil {
		t.Fatal(err)
	}
	expectRawText(t, aGateway, `{"t":"rtc","v":1,"kind":"offer","sdp":"room-a-only"}`)

	// Nothing else arrived: each socket is read once more with a short deadline and must time out.
	for name, conn := range map[string]*websocket.Conn{"room B client": bClient, "room B gateway": bGateway, "room A client": aClient} {
		_ = conn.SetReadDeadline(time.Now().Add(250 * time.Millisecond))
		if _, data, err := conn.ReadMessage(); err == nil {
			t.Fatalf("%s received a frame from another room: %q", name, data)
		} else {
			var netErr net.Error
			if !errors.As(err, &netErr) || !netErr.Timeout() {
				t.Fatalf("%s: want a read timeout, got %v", name, err)
			}
		}
	}
}

// TestTurnCredentialsExpireScopedAndBounded: TURN credentials expire after the TURN TTL, belong to one room
// and one server secret, and the TTL is kept within 60 s … 24 h by the configuration.
func TestTurnCredentialsExpireScopedAndBounded(t *testing.T) {
	now := time.Unix(1_700_000_000, 0)
	secret := "turn-secret-for-tests"
	roomA, roomB := testPair(t)

	userA, passA := turnCredentials(secret, roomA, now, time.Hour)
	expiry, room, ok := strings.Cut(userA, ":")
	if !ok || room != roomA {
		t.Fatalf("turn username: %q", userA)
	}
	if want := strconv.FormatInt(now.Add(time.Hour).Unix(), 10); expiry != want {
		t.Fatalf("turn expiry: got %s, want %s", expiry, want)
	}
	mac := hmac.New(sha1.New, []byte(secret))
	_, _ = mac.Write([]byte(userA))
	if want := base64.StdEncoding.EncodeToString(mac.Sum(nil)); passA != want {
		t.Fatalf("turn password does not follow the REST formula")
	}

	// Another room and another secret: neither may present room A's credential.
	userB, passB := turnCredentials(secret, roomB, now, time.Hour)
	if userA == userB || passA == passB {
		t.Fatalf("room B reuses room A's credential: %s/%s", userB, passB)
	}
	_, passOther := turnCredentials("another-secret", roomA, now, time.Hour)
	if passOther == passA {
		t.Fatal("another server secret produced room A's password")
	}
	// The expiry follows the TTL: a 60 s credential is valid until now + 60 s, not now + 1 h.
	userShort, _ := turnCredentials(secret, roomA, now, 60*time.Second)
	if want := strconv.FormatInt(now.Add(60*time.Second).Unix(), 10) + ":" + roomA; userShort != want {
		t.Fatalf("short turn credential: got %q, want %q", userShort, want)
	}

	// Configuration bounds: 60 s and 24 h are accepted, one second outside either side is refused.
	base := map[string]string{"TURN_SECRET": secret, "TURN_URLS": "turn:bridge.test:3478"}
	withTTL := func(value string) map[string]string {
		out := map[string]string{}
		for k, v := range base {
			out[k] = v
		}
		out["TURN_TTL_SECONDS"] = value
		return out
	}
	for _, value := range []string{"60", "86400"} {
		m := withTTL(value)
		cfg, err := loadConfig(func(k string) string { return m[k] })
		if err != nil {
			t.Fatalf("TURN_TTL_SECONDS=%s refused: %v", value, err)
		}
		want, _ := strconv.Atoi(value)
		if cfg.TurnTTL != time.Duration(want)*time.Second {
			t.Fatalf("TURN_TTL_SECONDS=%s: %v", value, cfg.TurnTTL)
		}
	}
	for _, value := range []string{"59", "86401"} {
		m := withTTL(value)
		if _, err := loadConfig(func(k string) string { return m[k] }); err == nil {
			t.Fatalf("TURN_TTL_SECONDS=%s accepted", value)
		}
	}
}
