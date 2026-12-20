package main

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"regexp"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Pairing values carried in the QR code (protocol/REMOTE.md §1).
var (
	roomPattern   = regexp.MustCompile(`^[A-Za-z0-9_-]{22}$`)
	secretPattern = regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`)
	pushPattern   = regexp.MustCompile(`^[0-9a-fA-F]{64,200}$`)
)

const maxGatewayName = 64

func validRoom(room string) bool {
	return roomPattern.MatchString(room)
}

func validSecret(secret string) bool {
	return secretPattern.MatchString(secret)
}

func validPushToken(token string) bool {
	return pushPattern.MatchString(token)
}

// validGatewayName accepts a printable name of at most 64 bytes, with no control characters.
func validGatewayName(name string) bool {
	if len(name) == 0 || len(name) > maxGatewayName {
		return false
	}
	for _, r := range name {
		if r < 0x20 || r == 0x7f {
			return false
		}
	}
	return true
}

// hashSecret returns hex(SHA-256(decoded secret)). Only this hash is stored.
func hashSecret(secret string) (string, error) {
	if !validSecret(secret) {
		return "", errors.New("invalid secret")
	}
	raw, err := base64.RawURLEncoding.DecodeString(secret)
	if err != nil || len(raw) != 32 {
		return "", errors.New("invalid secret")
	}
	sum := sha256.Sum256(raw)
	return hex.EncodeToString(sum[:]), nil
}

func secretMatches(storedHash, secret string) bool {
	hash, err := hashSecret(secret)
	if err != nil {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(storedHash), []byte(hash)) == 1
}

func randomToken(bytes int) (string, error) {
	buf := make([]byte, bytes)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return base64.RawURLEncoding.EncodeToString(buf), nil
}

func ticketHash(ticket string) string {
	sum := sha256.Sum256([]byte(ticket))
	return hex.EncodeToString(sum[:])
}

// turnCredentials builds coturn's TURN REST credentials for a room.
func turnCredentials(secret, room string, now time.Time, ttl time.Duration) (username, password string) {
	username = strconv.FormatInt(now.Add(ttl).Unix(), 10) + ":" + room
	mac := hmac.New(sha1.New, []byte(secret))
	mac.Write([]byte(username))
	password = base64.StdEncoding.EncodeToString(mac.Sum(nil))
	return username, password
}

// ticketStore hands out single-use WebSocket tickets, keeping only their hashes in memory.
type ticket struct {
	room    string
	role    string
	expires time.Time
}

type ticketStore struct {
	mu      sync.Mutex
	tickets map[string]ticket
	now     func() time.Time
	ttl     time.Duration
}

func newTicketStore(now func() time.Time) *ticketStore {
	return &ticketStore{tickets: map[string]ticket{}, now: now, ttl: 60 * time.Second}
}

func (s *ticketStore) issue(room, role string) (string, error) {
	token, err := randomToken(32)
	if err != nil {
		return "", err
	}
	now := s.now()
	s.mu.Lock()
	for key, t := range s.tickets {
		if !t.expires.After(now) {
			delete(s.tickets, key)
		}
	}
	if len(s.tickets) >= 100000 {
		s.mu.Unlock()
		return "", errors.New("too many open tickets")
	}
	s.tickets[ticketHash(token)] = ticket{room: room, role: role, expires: now.Add(s.ttl)}
	s.mu.Unlock()
	return token, nil
}

func (s *ticketStore) take(token string) (ticket, bool) {
	key := ticketHash(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	t, ok := s.tickets[key]
	if !ok {
		return ticket{}, false
	}
	delete(s.tickets, key)
	if !t.expires.After(s.now()) {
		return ticket{}, false
	}
	return t, true
}

// rateLimiter is a per-key token bucket (HTTP requests per minute).
type rateLimiter struct {
	mu    sync.Mutex
	rate  float64
	burst float64
	items map[string]*tokenBucket
	now   func() time.Time
}

type tokenBucket struct {
	tokens float64
	last   time.Time
	rate   float64
	burst  float64
}

func (b *tokenBucket) take(now time.Time, cost float64) bool {
	if elapsed := now.Sub(b.last).Seconds(); elapsed > 0 {
		b.tokens += elapsed * b.rate
		if b.tokens > b.burst {
			b.tokens = b.burst
		}
		b.last = now
	}
	if b.tokens < cost {
		return false
	}
	b.tokens -= cost
	return true
}

func newRateLimiter(perMinute int, now func() time.Time) *rateLimiter {
	return &rateLimiter{
		rate:  float64(perMinute) / 60,
		burst: float64(perMinute),
		items: map[string]*tokenBucket{},
		now:   now,
	}
}

func (l *rateLimiter) allow(key string) bool {
	if l == nil || l.burst <= 0 {
		return true
	}
	now := l.now()
	l.mu.Lock()
	defer l.mu.Unlock()
	if len(l.items) > 4096 {
		for k, b := range l.items {
			if now.Sub(b.last) > 10*time.Minute {
				delete(l.items, k)
			}
		}
	}
	b := l.items[key]
	if b == nil {
		b = &tokenBucket{tokens: l.burst, last: now, rate: l.rate, burst: l.burst}
		l.items[key] = b
	}
	return b.take(now, 1)
}

// socketLimiter bounds one WebSocket: 4,000 messages and 8 MiB per minute (REMOTE.md §3.3).
type socketLimiter struct {
	mu    sync.Mutex
	msgs  tokenBucket
	bytes tokenBucket
	now   func() time.Time
}

func newSocketLimiter(now func() time.Time) *socketLimiter {
	return &socketLimiter{
		msgs:  tokenBucket{tokens: 4000, rate: 4000.0 / 60, burst: 4000},
		bytes: tokenBucket{tokens: 8 << 20, rate: float64(8<<20) / 60, burst: 8 << 20},
		now:   now,
	}
}

func (l *socketLimiter) allow(size int) bool {
	l.mu.Lock()
	defer l.mu.Unlock()
	now := l.now()
	if !l.msgs.take(now, 1) {
		return false
	}
	return l.bytes.take(now, float64(size))
}

func firstHeaderValue(value string) string {
	if i := strings.IndexByte(value, ','); i >= 0 {
		value = value[:i]
	}
	return strings.TrimSpace(value)
}
