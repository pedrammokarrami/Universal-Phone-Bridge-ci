package main

import (
	"sync"
	"time"

	"github.com/gorilla/websocket"
)

const (
	maxBinaryBytes = 72000
	maxTextBytes   = 16384
	writeTimeout   = 10 * time.Second
	pingEvery      = 25 * time.Second
	readTimeout    = 75 * time.Second
	writeQueue     = 32
	wakeEvery      = 10 * time.Second
)

type outgoing struct {
	typ  int
	data []byte
}

// peer is one WebSocket bound to a room and a role (gateway or client).
type peer struct {
	svc     *Server
	room    string
	role    string
	ws      *websocket.Conn
	out     chan outgoing
	done    chan struct{}
	once    sync.Once
	limiter *socketLimiter
}

func newPeer(svc *Server, ws *websocket.Conn, room, role string) *peer {
	return &peer{
		svc: svc, room: room, role: role, ws: ws,
		out: make(chan outgoing, writeQueue), done: make(chan struct{}),
		limiter: newSocketLimiter(svc.now),
	}
}

// send queues one frame. It blocks (with backpressure) when the socket is slow;
// a stalled socket is closed instead of silently dropping a record.
func (p *peer) send(typ int, data []byte) bool {
	timer := time.NewTimer(5 * time.Second)
	defer timer.Stop()
	select {
	case p.out <- outgoing{typ: typ, data: data}:
		p.svc.metrics.framesOut.Add(1)
		p.svc.metrics.bytesOut.Add(int64(len(data)))
		return true
	case <-p.done:
		p.svc.metrics.sendFailed.Add(1)
		return false
	case <-timer.C:
		p.svc.metrics.sendFailed.Add(1)
		p.closeWith(4008, "write stalled")
		return false
	}
}

func (p *peer) closeWith(code int, reason string) {
	p.once.Do(func() {
		close(p.done)
		_ = p.ws.WriteControl(websocket.CloseMessage, websocket.FormatCloseMessage(code, reason), time.Now().Add(2*time.Second))
		_ = p.ws.Close()
		// Safe fields only: the room id, the role, the close code and the fixed reason (never a frame).
		p.svc.log.Info("ws closed", "room", p.room, "role", p.role, "code", code, "reason", reason)
	})
}

func (p *peer) writePump() {
	ticker := time.NewTicker(pingEvery)
	defer ticker.Stop()
	for {
		select {
		case msg := <-p.out:
			_ = p.ws.SetWriteDeadline(time.Now().Add(writeTimeout))
			if err := p.ws.WriteMessage(msg.typ, msg.data); err != nil {
				p.closeWith(1011, "write failed")
				return
			}
		case <-ticker.C:
			_ = p.ws.SetWriteDeadline(time.Now().Add(writeTimeout))
			if err := p.ws.WriteMessage(websocket.PingMessage, nil); err != nil {
				p.closeWith(1011, "ping failed")
				return
			}
		case <-p.done:
			return
		}
	}
}

func (p *peer) readLoop(h *hub) {
	_ = p.ws.SetReadDeadline(time.Now().Add(readTimeout))
	p.ws.SetPongHandler(func(string) error {
		return p.ws.SetReadDeadline(time.Now().Add(readTimeout))
	})
	for {
		typ, data, err := p.ws.ReadMessage()
		if err != nil {
			return
		}
		if typ != websocket.BinaryMessage && typ != websocket.TextMessage {
			continue
		}
		p.svc.metrics.framesIn.Add(1)
		p.svc.metrics.bytesIn.Add(int64(len(data)))
		if !p.limiter.allow(len(data)) {
			p.svc.metrics.droppedRateLimited.Add(1)
			p.closeWith(1008, "rate limited")
			return
		}
		switch typ {
		case websocket.BinaryMessage:
			if len(data) > maxBinaryBytes {
				p.svc.metrics.droppedTooLarge.Add(1)
				p.closeWith(1009, "message too large")
				return
			}
			h.relay(p, typ, data)
		case websocket.TextMessage:
			if len(data) > maxTextBytes {
				p.svc.metrics.droppedTooLarge.Add(1)
				p.closeWith(1009, "message too large")
				return
			}
			if p.svc.control(p, h, data) {
				continue
			}
			h.relay(p, typ, data)
		}
	}
}

func otherRole(role string) string {
	if role == "gateway" {
		return "client"
	}
	return "gateway"
}

// hub holds at most one gateway and one client socket for one room.
type hub struct {
	svc      *Server
	room     string
	mu       sync.Mutex
	peers    map[string]*peer
	wakeLast time.Time
}

func newHub(svc *Server, room string) *hub {
	return &hub{svc: svc, room: room, peers: map[string]*peer{}}
}

func (h *hub) attach(p *peer) {
	h.mu.Lock()
	old := h.peers[p.role]
	h.peers[p.role] = p
	other := h.peers[otherRole(p.role)]
	h.mu.Unlock()

	if old != nil && old != p {
		old.closeWith(4001, "replaced")
	}
	// The hello is always first on a new socket, before any peer event or frame.
	p.send(websocket.TextMessage, helloEvent(p.role))
	if other != nil && other != p {
		p.send(websocket.TextMessage, peerEvent("joined"))
		other.send(websocket.TextMessage, peerEvent("joined"))
	}
}

func (h *hub) detach(p *peer) {
	h.mu.Lock()
	current := h.peers[p.role] == p
	if current {
		delete(h.peers, p.role)
	}
	other := h.peers[otherRole(p.role)]
	h.mu.Unlock()
	if !current {
		// A replaced socket is already gone from the room: its successor is the
		// one attached now, so the other peer must not see it as leaving.
		return
	}
	if other != nil && other != p {
		other.send(websocket.TextMessage, peerEvent("left"))
	}
	h.svc.hubs.removeEmpty(h)
}

// relay forwards one frame byte-for-byte to the other role. With no other peer
// the frame is dropped: the server never queues or stores content.
func (h *hub) relay(p *peer, typ int, data []byte) {
	h.mu.Lock()
	other := h.peers[otherRole(p.role)]
	h.mu.Unlock()
	if other == nil || other == p {
		h.svc.metrics.droppedNoPeer.Add(1)
		return
	}
	copied := append([]byte(nil), data...)
	other.send(typ, copied)
}

func (h *hub) peer(role string) *peer {
	h.mu.Lock()
	defer h.mu.Unlock()
	return h.peers[role]
}

func (h *hub) closeAll(code int, reason string) {
	h.mu.Lock()
	peers := make([]*peer, 0, len(h.peers))
	for _, p := range h.peers {
		peers = append(peers, p)
	}
	h.peers = map[string]*peer{}
	h.mu.Unlock()
	for _, p := range peers {
		p.closeWith(code, reason)
	}
}

// hubRegistry maps a room id to its hub while at least one socket is attached.
type hubRegistry struct {
	mu   sync.Mutex
	hubs map[string]*hub
}

func newHubRegistry() *hubRegistry {
	return &hubRegistry{hubs: map[string]*hub{}}
}

func (r *hubRegistry) attach(p *peer) *hub {
	r.mu.Lock()
	h := r.hubs[p.room]
	if h == nil {
		h = newHub(p.svc, p.room)
		r.hubs[p.room] = h
	}
	r.mu.Unlock()
	h.attach(p)
	return h
}

func (r *hubRegistry) remove(h *hub) {
	r.mu.Lock()
	if r.hubs[h.room] == h {
		delete(r.hubs, h.room)
	}
	r.mu.Unlock()
}

// removeEmpty drops a hub only when no socket attached to it while the registry
// was locked, so a concurrent attach is never detached from the registry.
func (r *hubRegistry) removeEmpty(h *hub) {
	r.mu.Lock()
	defer r.mu.Unlock()
	h.mu.Lock()
	empty := len(h.peers) == 0
	h.mu.Unlock()
	if empty && r.hubs[h.room] == h {
		delete(r.hubs, h.room)
	}
}

func (r *hubRegistry) removeRoom(room string) *hub {
	r.mu.Lock()
	h := r.hubs[room]
	delete(r.hubs, room)
	r.mu.Unlock()
	return h
}

func (r *hubRegistry) list() []*hub {
	r.mu.Lock()
	defer r.mu.Unlock()
	out := make([]*hub, 0, len(r.hubs))
	for _, h := range r.hubs {
		out = append(out, h)
	}
	return out
}

func (r *hubRegistry) closeAll() {
	for _, h := range r.list() {
		h.closeAll(1001, "server stopping")
	}
}

func helloEvent(role string) []byte {
	return []byte(`{"t":"hello","role":"` + role + `"}`)
}

func peerEvent(state string) []byte {
	return []byte(`{"t":"peer","state":"` + state + `"}`)
}
