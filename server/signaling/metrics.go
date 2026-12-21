package main

import (
	"fmt"
	"io"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
)

// Metrics holds the signaling server's counters. They are process-wide totals only: never a room id, a role, a
// secret, a ticket or a client address, so a scrape has a fixed size whatever the traffic and leaks nothing
// (docs/remote-security-audit.md: logs and metrics carry counts and fixed names, never content).
type Metrics struct {
	wsOpen   atomic.Int64
	wsOpened atomic.Int64
	wsClosed atomic.Int64

	framesIn  atomic.Int64
	bytesIn   atomic.Int64
	framesOut atomic.Int64
	bytesOut  atomic.Int64

	droppedNoPeer      atomic.Int64
	droppedRateLimited atomic.Int64
	droppedTooLarge    atomic.Int64
	sendFailed         atomic.Int64

	authFailures atomic.Int64
	rateLimited  atomic.Int64
	turnsIssued  atomic.Int64

	wakesPushed  atomic.Int64
	wakesFailed  atomic.Int64
	wakesSkipped atomic.Int64

	reqMu    sync.Mutex
	requests map[requestKey]int64
}

type requestKey struct {
	method string
	route  string
	status int
}

func newMetrics() *Metrics { return &Metrics{requests: map[requestKey]int64{}} }

// request counts one HTTP answer by its fixed route and its status.
func (m *Metrics) request(method, route string, status int) {
	m.reqMu.Lock()
	m.requests[requestKey{method: method, route: route, status: status}]++
	m.reqMu.Unlock()
}

// WriteTo writes the Prometheus text exposition (format 0.0.4). Reading it changes nothing.
func (m *Metrics) WriteTo(w io.Writer, rooms int) error {
	var b strings.Builder
	gauge := func(name, help string, v int64) {
		fmt.Fprintf(&b, "# HELP %s %s\n# TYPE %s gauge\n%s %d\n", name, help, name, name, v)
	}
	counter := func(name, help string, v int64) {
		fmt.Fprintf(&b, "# HELP %s %s\n# TYPE %s counter\n%s %d\n", name, help, name, name, v)
	}

	gauge("tether_rooms", "Rooms currently stored (not expired).", int64(rooms))
	gauge("tether_ws_connections_open", "WebSocket peers attached right now.", m.wsOpen.Load())
	counter("tether_ws_connections_opened_total", "WebSocket upgrades completed.", m.wsOpened.Load())
	counter("tether_ws_connections_closed_total", "WebSocket peers that ended.", m.wsClosed.Load())

	counter("tether_ws_frames_in_total", "WebSocket frames read.", m.framesIn.Load())
	counter("tether_ws_bytes_in_total", "Bytes of WebSocket frames read.", m.bytesIn.Load())
	counter("tether_ws_frames_out_total", "WebSocket frames queued for sending.", m.framesOut.Load())
	counter("tether_ws_bytes_out_total", "Bytes of WebSocket frames queued for sending.", m.bytesOut.Load())

	counter("tether_ws_dropped_no_peer_total", "Relayed frames dropped because the other role is not attached.", m.droppedNoPeer.Load())
	counter("tether_ws_dropped_rate_limited_total", "WebSocket peers closed for exceeding their per-socket limit.", m.droppedRateLimited.Load())
	counter("tether_ws_dropped_too_large_total", "WebSocket peers closed for a frame over the limit.", m.droppedTooLarge.Load())
	counter("tether_ws_send_failed_total", "Frames that could not be queued for sending (socket gone or stalled).", m.sendFailed.Load())

	counter("tether_auth_failures_total", "Requests refused with 401 or 403 (HTTPS required, wrong secret, unknown or used ticket).", m.authFailures.Load())
	counter("tether_rate_limited_total", "Requests refused with 429 (per-address or per-socket limit).", m.rateLimited.Load())
	counter("tether_turn_credentials_issued_total", "TURN credentials issued.", m.turnsIssued.Load())

	counter("tether_wakes_total", "PushKit wakes pushed to APNs.", m.wakesPushed.Load())
	counter("tether_wakes_failed_total", "PushKit wakes APNs refused or could not receive.", m.wakesFailed.Load())
	counter("tether_wakes_skipped_total", "Wake requests answered without a push (client online, no APNs, no token, rate limited).", m.wakesSkipped.Load())

	m.reqMu.Lock()
	keys := make([]requestKey, 0, len(m.requests))
	for k := range m.requests {
		keys = append(keys, k)
	}
	sort.Slice(keys, func(i, j int) bool {
		if keys[i].route != keys[j].route {
			return keys[i].route < keys[j].route
		}
		if keys[i].method != keys[j].method {
			return keys[i].method < keys[j].method
		}
		return keys[i].status < keys[j].status
	})
	fmt.Fprintf(&b, "# HELP tether_http_requests_total HTTP answers by route and status.\n# TYPE tether_http_requests_total counter\n")
	for _, k := range keys {
		fmt.Fprintf(&b, "tether_http_requests_total{route=%q,method=%q,status=\"%d\"} %d\n", k.route, k.method, k.status, m.requests[k])
	}
	m.reqMu.Unlock()

	_, err := io.WriteString(w, b.String())
	return err
}
