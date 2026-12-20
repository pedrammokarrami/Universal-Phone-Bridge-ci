package main

import (
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"sync"
	"time"
)

var (
	ErrInvalid      = errors.New("invalid input")
	ErrRoomExists   = errors.New("room already exists")
	ErrNotFound     = errors.New("room not found")
	ErrUnauthorized = errors.New("wrong room or secret")
	ErrExpired      = errors.New("room expired")
	ErrTooManyRooms = errors.New("too many rooms")
)

// Room is all the signaling server stores. It never holds SMS, contacts, call
// history, audio or any other private content (protocol/REMOTE.md §7).
type Room struct {
	ID          string    `json:"room"`
	SecretHash  string    `json:"secretHash"`
	GatewayName string    `json:"gatewayName,omitempty"`
	ClientPush  string    `json:"clientPush,omitempty"`
	CreatedAt   time.Time `json:"createdAt"`
	UpdatedAt   time.Time `json:"updatedAt"`
	ExpiresAt   time.Time `json:"expiresAt"`
}

type storedFile struct {
	Version int     `json:"version"`
	Rooms   []*Room `json:"rooms"`
}

// Store is a small, atomic JSON file: one record per room, 0600 on disk.
type Store struct {
	mu       sync.Mutex
	path     string
	ttl      time.Duration
	maxRooms int
	rooms    map[string]*Room
	now      func() time.Time
}

func openStore(path string, ttl time.Duration, maxRooms int, now func() time.Time) (*Store, error) {
	if now == nil {
		now = time.Now
	}
	if path == "" {
		return nil, errors.New("the store needs a file path")
	}
	store := &Store{path: path, ttl: ttl, maxRooms: maxRooms, rooms: map[string]*Room{}, now: now}
	if err := os.MkdirAll(filepath.Dir(path), 0o700); err != nil {
		return nil, fmt.Errorf("create data directory: %w", err)
	}
	data, err := os.ReadFile(path)
	switch {
	case err == nil:
		var file storedFile
		if err := json.Unmarshal(data, &file); err != nil {
			return nil, fmt.Errorf("read %s: %w", path, err)
		}
		for _, room := range file.Rooms {
			if room == nil || !validRoom(room.ID) || room.SecretHash == "" {
				return nil, errors.New("the store holds an invalid room")
			}
			store.rooms[room.ID] = room
		}
		changed := store.pruneLocked()
		if len(store.rooms) > maxRooms {
			changed = true
		}
		if changed {
			if err := store.saveLocked(); err != nil {
				return nil, err
			}
		}
	case os.IsNotExist(err):
	default:
		return nil, fmt.Errorf("read %s: %w", path, err)
	}
	return store, nil
}

func (s *Store) pruneLocked() bool {
	now := s.now()
	changed := false
	for id, room := range s.rooms {
		if !room.ExpiresAt.After(now) {
			delete(s.rooms, id)
			changed = true
		}
	}
	return changed
}

func (s *Store) saveLocked() error {
	file := storedFile{Version: 1, Rooms: make([]*Room, 0, len(s.rooms))}
	for _, room := range s.rooms {
		file.Rooms = append(file.Rooms, room)
	}
	// Stable output, so an unchanged store rewrites the same bytes.
	sortRooms(file.Rooms)
	data, err := json.MarshalIndent(file, "", "  ")
	if err != nil {
		return err
	}
	dir := filepath.Dir(s.path)
	tmp, err := os.CreateTemp(dir, ".signaling-*.tmp")
	if err != nil {
		return err
	}
	name := tmp.Name()
	defer os.Remove(name)
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(append(data, '\n')); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	return os.Rename(name, s.path)
}

func sortRooms(rooms []*Room) {
	for i := 1; i < len(rooms); i++ {
		for j := i; j > 0 && rooms[j].ID < rooms[j-1].ID; j-- {
			rooms[j], rooms[j-1] = rooms[j-1], rooms[j]
		}
	}
}

// Register creates a room. The caller generates the room id and the secret; only
// SHA-256(secret) is kept.
func (s *Store) Register(room, secret, gatewayName string) error {
	if !validRoom(room) || !validSecret(secret) || !validGatewayName(gatewayName) {
		return ErrInvalid
	}
	hash, err := hashSecret(secret)
	if err != nil {
		return ErrInvalid
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	now := s.now()
	s.pruneLocked()
	if existing, ok := s.rooms[room]; ok && existing.ExpiresAt.After(now) {
		return ErrRoomExists
	}
	if len(s.rooms) >= s.maxRooms {
		return ErrTooManyRooms
	}
	previous := s.rooms[room]
	s.rooms[room] = &Room{
		ID: room, SecretHash: hash, GatewayName: gatewayName,
		CreatedAt: now, UpdatedAt: now, ExpiresAt: now.Add(s.ttl),
	}
	if err := s.saveLocked(); err != nil {
		if previous != nil {
			s.rooms[room] = previous
		} else {
			delete(s.rooms, room)
		}
		return err
	}
	return nil
}

// verifyLocked checks a room and secret with a constant-time hash comparison.
// The caller holds s.mu.
func (s *Store) verifyLocked(room, secret string) (*Room, error) {
	if !validRoom(room) || !validSecret(secret) {
		return nil, ErrInvalid
	}
	entry, ok := s.rooms[room]
	if !ok {
		return nil, ErrNotFound
	}
	if !entry.ExpiresAt.After(s.now()) {
		delete(s.rooms, room)
		_ = s.saveLocked()
		return nil, ErrExpired
	}
	if !secretMatches(entry.SecretHash, secret) {
		return nil, ErrUnauthorized
	}
	return entry, nil
}

// Verify checks the room and secret without changing the stored metadata.
func (s *Store) Verify(room, secret string) (Room, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	entry, err := s.verifyLocked(room, secret)
	if err != nil {
		return Room{}, err
	}
	return *entry, nil
}

// Renew extends the room expiry without changing its secret.
func (s *Store) Renew(room, secret string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	entry, err := s.verifyLocked(room, secret)
	if err != nil {
		return err
	}
	now := s.now()
	oldUpdated, oldExpires := entry.UpdatedAt, entry.ExpiresAt
	entry.UpdatedAt = now
	entry.ExpiresAt = now.Add(s.ttl)
	if err := s.saveLocked(); err != nil {
		entry.UpdatedAt, entry.ExpiresAt = oldUpdated, oldExpires
		return err
	}
	return nil
}

// Rotate replaces the room secret (and its stored hash), revoking earlier QR codes.
func (s *Store) Rotate(room, secret, newSecret string) error {
	if !validSecret(newSecret) {
		return ErrInvalid
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	entry, err := s.verifyLocked(room, secret)
	if err != nil {
		return err
	}
	hash, err := hashSecret(newSecret)
	if err != nil {
		return ErrInvalid
	}
	if hash == entry.SecretHash {
		return ErrInvalid
	}
	now := s.now()
	oldHash, oldUpdated, oldExpires := entry.SecretHash, entry.UpdatedAt, entry.ExpiresAt
	entry.SecretHash = hash
	entry.UpdatedAt = now
	entry.ExpiresAt = now.Add(s.ttl)
	if err := s.saveLocked(); err != nil {
		entry.SecretHash, entry.UpdatedAt, entry.ExpiresAt = oldHash, oldUpdated, oldExpires
		return err
	}
	return nil
}

// SetClientPush stores the iOS client's PushKit token (metadata only).
func (s *Store) SetClientPush(room, secret, role, token string) error {
	if role != "client" || !validPushToken(token) {
		return ErrInvalid
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	entry, err := s.verifyLocked(room, secret)
	if err != nil {
		return err
	}
	oldPush, oldUpdated := entry.ClientPush, entry.UpdatedAt
	entry.ClientPush = token
	entry.UpdatedAt = s.now()
	if err := s.saveLocked(); err != nil {
		entry.ClientPush, entry.UpdatedAt = oldPush, oldUpdated
		return err
	}
	return nil
}

// Get returns the room metadata for the hub and APNs, or false when it is gone.
func (s *Store) Get(room string) (Room, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	entry, ok := s.rooms[room]
	if !ok || !entry.ExpiresAt.After(s.now()) {
		return Room{}, false
	}
	return *entry, true
}

// Count reports the rooms that have not expired.
func (s *Store) Count() int {
	s.mu.Lock()
	defer s.mu.Unlock()
	s.pruneLocked()
	return len(s.rooms)
}
