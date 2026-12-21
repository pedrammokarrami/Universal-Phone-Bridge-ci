package main

import (
	"bufio"
	"context"
	"encoding/json"
	"errors"
	"io"
	"log/slog"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/gorilla/websocket"
)

const serviceVersion = "1.0.0"

// Server routes and authenticates; it never parses or stores Tether records.
type Server struct {
	cfg      Config
	store    *Store
	tickets  *ticketStore
	apns     *APNS
	log      *slog.Logger
	metrics  *Metrics
	upgrader websocket.Upgrader
	limiter  *rateLimiter
	hubs     *hubRegistry
	now      func() time.Time
}

func newServer(cfg Config, store *Store, apns *APNS, logger *slog.Logger, now func() time.Time) *Server {
	if now == nil {
		now = time.Now
	}
	if logger == nil {
		logger = slog.New(slog.NewTextHandler(io.Discard, nil))
	}
	s := &Server{
		cfg: cfg, store: store, apns: apns, log: logger, metrics: newMetrics(),
		tickets: newTicketStore(now), limiter: newRateLimiter(cfg.RatePerMinute, now),
		hubs: newHubRegistry(), now: now,
	}
	s.upgrader = websocket.Upgrader{
		ReadBufferSize:  4096,
		WriteBufferSize: 4096,
		CheckOrigin: func(r *http.Request) bool {
			origin := strings.TrimSpace(r.Header.Get("Origin"))
			if origin == "" {
				return true // native clients send no Origin
			}
			return strings.HasPrefix(origin, "https://") || (cfg.AllowInsecure && strings.HasPrefix(origin, "http://"))
		},
	}
	return s
}

func (s *Server) close() {
	s.hubs.closeAll()
}

// pruneRooms closes connected sockets whose room expired or was removed.
func (s *Server) pruneRooms() {
	for _, h := range s.hubs.list() {
		if _, ok := s.store.Get(h.room); !ok {
			if s.hubs.removeRoom(h.room) != nil {
				h.closeAll(4002, "room expired")
			}
		}
	}
}

func (s *Server) handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.route("GET", "/healthz", s.handleHealth))
	mux.HandleFunc("GET /metrics", s.route("GET", "/metrics", s.handleMetrics))
	mux.HandleFunc("POST /v1/rooms", s.route("POST", "/v1/rooms", s.secure(s.limit(s.handleRegister))))
	mux.HandleFunc("POST /v1/rooms/join", s.route("POST", "/v1/rooms/join", s.secure(s.limit(s.handleJoin))))
	mux.HandleFunc("POST /v1/rooms/renew", s.route("POST", "/v1/rooms/renew", s.secure(s.limit(s.handleRenew))))
	mux.HandleFunc("POST /v1/rooms/rotate", s.route("POST", "/v1/rooms/rotate", s.secure(s.limit(s.handleRotate))))
	mux.HandleFunc("POST /v1/rooms/push", s.route("POST", "/v1/rooms/push", s.secure(s.limit(s.handlePush))))
	mux.HandleFunc("POST /v1/turn", s.route("POST", "/v1/turn", s.secure(s.limit(s.handleTurn))))
	mux.HandleFunc("GET /v1/ws", s.route("GET", "/v1/ws", s.secure(s.handleWS)))
	return mux
}

// statusRecorder keeps the status a handler answered with (the WebSocket upgrade answers 101 through the
// hijacked connection, so its own WriteHeader is never called).
type statusRecorder struct {
	http.ResponseWriter
	status   int
	wrote    bool
	hijacked bool
}

func (r *statusRecorder) WriteHeader(status int) {
	if !r.wrote {
		r.status = status
		r.wrote = true
	}
	r.ResponseWriter.WriteHeader(status)
}

func (r *statusRecorder) Write(b []byte) (int, error) {
	if !r.wrote {
		r.status = http.StatusOK
		r.wrote = true
	}
	return r.ResponseWriter.Write(b)
}

func (r *statusRecorder) Hijack() (net.Conn, *bufio.ReadWriter, error) {
	h, ok := r.ResponseWriter.(http.Hijacker)
	if !ok {
		return nil, nil, errors.New("hijack is not supported")
	}
	r.hijacked = true
	return h.Hijack()
}

// route counts every answer and logs one structured line with fixed fields only: the method, the route pattern,
// the status and how long it took. No path, query, header, ticket or body is ever logged.
func (s *Server) route(method, route string, next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		start := s.now()
		rec := &statusRecorder{ResponseWriter: w, status: http.StatusOK}
		next(rec, r)
		status := rec.status
		if rec.hijacked {
			status = http.StatusSwitchingProtocols
		}
		elapsed := s.now().Sub(start)
		if elapsed < 0 {
			elapsed = 0
		}
		s.metrics.request(method, route, status)
		switch status {
		case http.StatusUnauthorized, http.StatusForbidden:
			s.metrics.authFailures.Add(1)
		case http.StatusTooManyRequests:
			s.metrics.rateLimited.Add(1)
		}
		s.log.Info("http", "method", method, "route", route, "status", status, "ms", elapsed.Milliseconds())
	}
}

func (s *Server) secure(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.isSecure(r) {
			writeError(w, http.StatusForbidden, "HTTPS is required")
			return
		}
		next(w, r)
	}
}

func (s *Server) isSecure(r *http.Request) bool {
	if s.cfg.AllowInsecure || r.TLS != nil {
		return true
	}
	return s.cfg.TrustProxy && strings.EqualFold(firstHeaderValue(r.Header.Get("X-Forwarded-Proto")), "https")
}

func (s *Server) limit(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.limiter.allow(s.clientIP(r)) {
			writeError(w, http.StatusTooManyRequests, "rate limited")
			return
		}
		next(w, r)
	}
}

func (s *Server) clientIP(r *http.Request) string {
	if s.cfg.TrustProxy {
		if forwarded := firstHeaderValue(r.Header.Get("X-Forwarded-For")); forwarded != "" {
			return forwarded
		}
	}
	host, _, err := net.SplitHostPort(r.RemoteAddr)
	if err == nil {
		return host
	}
	return r.RemoteAddr
}

func writeJSON(w http.ResponseWriter, status int, value any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(value)
}

func writeError(w http.ResponseWriter, status int, msg string) {
	writeJSON(w, status, map[string]string{"error": msg})
}

func writeStoreError(w http.ResponseWriter, err error) {
	switch {
	case errors.Is(err, ErrInvalid):
		writeError(w, http.StatusBadRequest, "invalid input")
	case errors.Is(err, ErrRoomExists):
		writeError(w, http.StatusConflict, "room already exists")
	case errors.Is(err, ErrUnauthorized), errors.Is(err, ErrNotFound), errors.Is(err, ErrExpired):
		// The same answer for a missing room and a wrong secret: no room probing.
		writeError(w, http.StatusUnauthorized, "wrong room or secret")
	case errors.Is(err, ErrTooManyRooms):
		writeError(w, http.StatusServiceUnavailable, "the room limit is reached")
	default:
		writeError(w, http.StatusInternalServerError, "internal error")
	}
}

func readJSON(w http.ResponseWriter, r *http.Request, dst any) error {
	r.Body = http.MaxBytesReader(w, r.Body, 8<<10)
	decoder := json.NewDecoder(r.Body)
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(dst); err != nil {
		return err
	}
	if err := decoder.Decode(&struct{}{}); !errors.Is(err, io.EOF) {
		return errors.New("trailing data")
	}
	return nil
}

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]any{
		"ok": true, "service": "tether-signaling", "version": serviceVersion, "rooms": s.store.Count(),
	})
}

// handleMetrics answers the Prometheus text exposition: process-wide counters only, no room, secret or ticket.
func (s *Server) handleMetrics(w http.ResponseWriter, _ *http.Request) {
	w.Header().Set("Content-Type", "text/plain; version=0.0.4; charset=utf-8")
	w.Header().Set("Cache-Control", "no-store")
	var b strings.Builder
	err := s.metrics.WriteTo(&b, s.store.Count())
	if err != nil {
		writeError(w, http.StatusInternalServerError, "internal error")
		return
	}
	w.WriteHeader(http.StatusOK)
	_, _ = io.WriteString(w, b.String())
}

func (s *Server) handleRegister(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Room        string `json:"room"`
		Secret      string `json:"secret"`
		GatewayName string `json:"gatewayName"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if err := s.store.Register(body.Room, body.Secret, body.GatewayName); err != nil {
		writeStoreError(w, err)
		return
	}
	expiresAt := int64(0)
	if room, ok := s.store.Get(body.Room); ok {
		expiresAt = room.ExpiresAt.UnixMilli()
	}
	writeJSON(w, http.StatusCreated, map[string]any{"ok": true, "expiresAtMs": expiresAt})
}

func (s *Server) handleJoin(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Room   string `json:"room"`
		Secret string `json:"secret"`
		Role   string `json:"role"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if body.Role != "gateway" && body.Role != "client" {
		writeError(w, http.StatusBadRequest, "invalid input")
		return
	}
	room, err := s.store.Verify(body.Room, body.Secret)
	if err != nil {
		writeStoreError(w, err)
		return
	}
	ticket, err := s.tickets.issue(body.Room, body.Role)
	if err != nil {
		writeError(w, http.StatusServiceUnavailable, "could not issue a ticket")
		return
	}
	writeJSON(w, http.StatusOK, map[string]any{
		"ticket": ticket, "expiresInMs": 60000, "roomExpiresAtMs": room.ExpiresAt.UnixMilli(),
	})
}

func (s *Server) handleRenew(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Room   string `json:"room"`
		Secret string `json:"secret"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if err := s.store.Renew(body.Room, body.Secret); err != nil {
		writeStoreError(w, err)
		return
	}
	expiresAt := int64(0)
	if room, ok := s.store.Get(body.Room); ok {
		expiresAt = room.ExpiresAt.UnixMilli()
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "expiresAtMs": expiresAt})
}

func (s *Server) handleRotate(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Room      string `json:"room"`
		Secret    string `json:"secret"`
		NewSecret string `json:"newSecret"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if err := s.store.Rotate(body.Room, body.Secret, body.NewSecret); err != nil {
		writeStoreError(w, err)
		return
	}
	expiresAt := int64(0)
	if room, ok := s.store.Get(body.Room); ok {
		expiresAt = room.ExpiresAt.UnixMilli()
	}
	writeJSON(w, http.StatusOK, map[string]any{"ok": true, "expiresAtMs": expiresAt})
}

func (s *Server) handlePush(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Room   string `json:"room"`
		Secret string `json:"secret"`
		Role   string `json:"role"`
		Token  string `json:"token"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if err := s.store.SetClientPush(body.Room, body.Secret, body.Role, body.Token); err != nil {
		writeStoreError(w, err)
		return
	}
	writeJSON(w, http.StatusOK, map[string]bool{"ok": true})
}

func (s *Server) handleTurn(w http.ResponseWriter, r *http.Request) {
	var body struct {
		Room   string `json:"room"`
		Secret string `json:"secret"`
	}
	if err := readJSON(w, r, &body); err != nil {
		writeError(w, http.StatusBadRequest, "invalid JSON")
		return
	}
	if _, err := s.store.Verify(body.Room, body.Secret); err != nil {
		writeStoreError(w, err)
		return
	}
	if s.cfg.TurnSecret == "" || len(s.cfg.TurnURLs) == 0 {
		writeError(w, http.StatusServiceUnavailable, "TURN is not configured")
		return
	}
	username, password := turnCredentials(s.cfg.TurnSecret, body.Room, s.now(), s.cfg.TurnTTL)
	urls := append(append([]string{}, s.cfg.TurnURLs...), s.cfg.StunURLs...)
	s.metrics.turnsIssued.Add(1)
	writeJSON(w, http.StatusOK, map[string]any{
		"urls": urls, "username": username, "password": password, "ttlSeconds": int(s.cfg.TurnTTL.Seconds()),
	})
}

func bearerToken(header string) string {
	parts := strings.Fields(header)
	if len(parts) != 2 || !strings.EqualFold(parts[0], "Bearer") {
		return ""
	}
	return parts[1]
}

func (s *Server) handleWS(w http.ResponseWriter, r *http.Request) {
	if !s.limiter.allow(s.clientIP(r)) {
		writeError(w, http.StatusTooManyRequests, "rate limited")
		return
	}
	if !websocket.IsWebSocketUpgrade(r) {
		writeError(w, http.StatusBadRequest, "WebSocket upgrade required")
		return
	}
	token := bearerToken(r.Header.Get("Authorization"))
	if token == "" {
		writeError(w, http.StatusUnauthorized, "ticket required")
		return
	}
	issued, ok := s.tickets.take(token)
	if !ok {
		writeError(w, http.StatusUnauthorized, "invalid or expired ticket")
		return
	}
	if _, ok := s.store.Get(issued.room); !ok {
		writeError(w, http.StatusUnauthorized, "room expired")
		return
	}
	ws, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	ws.SetReadLimit(maxBinaryBytes)
	p := newPeer(s, ws, issued.room, issued.role)
	h := s.hubs.attach(p)
	s.metrics.wsOpen.Add(1)
	s.metrics.wsOpened.Add(1)
	// Safe fields only: the room id, the role and the close code/reason. Never a frame, a ticket or a header.
	s.log.Info("ws open", "room", issued.room, "role", issued.role)
	go p.writePump()
	p.readLoop(h)
	h.detach(p)
	p.closeWith(1000, "bye")
	s.metrics.wsOpen.Add(-1)
	s.metrics.wsClosed.Add(1)
}

// control handles the few text messages the server itself owns. It returns true
// when the message was handled here and must not be relayed.
func (s *Server) control(p *peer, h *hub, data []byte) bool {
	var header struct {
		T string `json:"t"`
	}
	if json.Unmarshal(data, &header) != nil {
		return false // unknown text is relayed byte-for-byte
	}
	switch header.T {
	case "ping":
		p.send(websocket.TextMessage, []byte(`{"t":"pong"}`))
		return true
	case "wake":
		if p.role != "gateway" {
			return false
		}
		go s.wake(p, h)
		return true
	default:
		return false
	}
}

func wakeAnswer(pushed bool, reason string) []byte {
	if pushed {
		return []byte(`{"t":"wake","pushed":true}`)
	}
	value, _ := json.Marshal(map[string]any{"t": "wake", "pushed": false, "reason": reason})
	return value
}

// wake sends a PushKit wake to an offline iOS client. The push carries only the
// room id and is never a call or an SMS by itself.
func (s *Server) wake(p *peer, h *hub) {
	answer := func(pushed bool, reason string) {
		switch {
		case pushed:
			s.metrics.wakesPushed.Add(1)
		case reason == "push failed":
			s.metrics.wakesFailed.Add(1)
		default:
			s.metrics.wakesSkipped.Add(1)
		}
		s.log.Info("wake", "room", h.room, "pushed", pushed, "reason", reason)
		p.send(websocket.TextMessage, wakeAnswer(pushed, reason))
	}
	if h.peer("client") != nil {
		answer(false, "client online")
		return
	}
	if s.apns == nil {
		answer(false, "apns not configured")
		return
	}
	room, ok := s.store.Get(h.room)
	if !ok || room.ClientPush == "" {
		answer(false, "no client push token")
		return
	}
	h.mu.Lock()
	now := s.now()
	if !h.wakeLast.IsZero() && now.Sub(h.wakeLast) < wakeEvery {
		h.mu.Unlock()
		answer(false, "rate limited")
		return
	}
	h.wakeLast = now
	h.mu.Unlock()

	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	if err := s.apns.Push(ctx, room.ClientPush, h.room); err != nil {
		// The error is sanitized by APNS.Push: it never carries the push token or the URL.
		s.log.Warn("apns push", "room", h.room, "err", err)
		answer(false, "push failed")
		return
	}
	answer(true, "")
}
