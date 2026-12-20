package main

import (
	"crypto/rand"
	"crypto/sha1"
	"crypto/hmac"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func testBytes(t *testing.T, n int) string {
	t.Helper()
	buf := make([]byte, n)
	if _, err := rand.Read(buf); err != nil {
		t.Fatal(err)
	}
	return base64.RawURLEncoding.EncodeToString(buf)
}

func testPair(t *testing.T) (string, string) {
	t.Helper()
	return testBytes(t, 16), testBytes(t, 32)
}

func TestConfigDefaultsAndValidation(t *testing.T) {
	cfg, err := loadConfig(func(string) string { return "" })
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Addr != ":8080" || cfg.DataFile != "/data/signaling.json" || cfg.AllowInsecure || cfg.TrustProxy {
		t.Fatalf("unexpected defaults: %+v", cfg)
	}
	if cfg.RoomTTL != 720*time.Hour || cfg.MaxRooms != 20000 || cfg.RatePerMinute != 60 || cfg.TurnTTL != time.Hour {
		t.Fatalf("unexpected default limits: %+v", cfg)
	}

	env := map[string]string{"APNS_KEY_FILE": "/tmp/key.p8"}
	_, err = loadConfig(func(key string) string { return env[key] })
	if err == nil || !strings.Contains(err.Error(), "APNS_") {
		t.Fatalf("partial APNs values must fail, got %v", err)
	}

	env = map[string]string{"TURN_SECRET": "s"}
	if _, err := loadConfig(func(key string) string { return env[key] }); err == nil {
		t.Fatal("TURN_SECRET with no TURN_URLS must fail")
	}

	env = map[string]string{"TURN_SECRET": "s", "TURN_URLS": "http://not-turn"}
	if _, err := loadConfig(func(key string) string { return env[key] }); err == nil {
		t.Fatal("a TURN URL that is not turn: must fail")
	}

	env = map[string]string{"PORT": "9000", "ROOM_TTL_HOURS": "24", "TURN_URLS": "turn:bridge.example:3478,turns:bridge.example:5349"}
	cfg, err = loadConfig(func(key string) string { return env[key] })
	if err != nil {
		t.Fatal(err)
	}
	if cfg.Addr != ":9000" || cfg.RoomTTL != 24*time.Hour || len(cfg.TurnURLs) != 2 {
		t.Fatalf("unexpected config: %+v", cfg)
	}
}

func TestAuthValidationAndHashing(t *testing.T) {
	room, secret := testPair(t)
	if !validRoom(room) || !validSecret(secret) {
		t.Fatal("generated pairing values must be valid")
	}
	if validRoom("short") || validSecret(strings.Repeat("A", 44)) || validPushToken("abc") {
		t.Fatal("invalid values were accepted")
	}
	if !validGatewayName("My phone") || validGatewayName("") || validGatewayName(strings.Repeat("a", 65)) || validGatewayName("bad\nname") {
		t.Fatal("gateway name validation is wrong")
	}
	hash, err := hashSecret(secret)
	if err != nil || len(hash) != 64 {
		t.Fatalf("hash: %q %v", hash, err)
	}
	if strings.Contains(hash, secret) || !secretMatches(hash, secret) || secretMatches(hash, testBytes(t, 32)) {
		t.Fatal("secret hash comparison is wrong")
	}
	if _, err := hashSecret("not-a-secret"); err == nil {
		t.Fatal("invalid secret must not hash")
	}
}

func TestTurnCredentials(t *testing.T) {
	now := time.Unix(1700000000, 0)
	username, password := turnCredentials("north", "1.2.3.4", now, time.Hour)
	if username != "1700003600:1.2.3.4" {
		t.Fatalf("username: %s", username)
	}
	// coturn's TURN REST credentials: base64(HMAC-SHA1(secret, username)).
	mac := hmac.New(sha1.New, []byte("north"))
	mac.Write([]byte(username))
	want := base64.StdEncoding.EncodeToString(mac.Sum(nil))
	if password != want {
		t.Fatalf("password %q, want %q", password, want)
	}
	// The final username has exactly base64(HMAC-SHA1) as its password, and the
	// expiry is the requested lifetime after now.
	room, _ := testPair(t)
	username, _ = turnCredentials("north", room, now, 2*time.Hour)
	if username != "1700007200:"+room {
		t.Fatalf("ttl is not in the username: %s", username)
	}
}

func TestTicketStoreSingleUseAndExpiry(t *testing.T) {
	now := time.Unix(1000, 0)
	clock := func() time.Time { return now }
	tickets := newTicketStore(clock)
	token, err := tickets.issue("room", "gateway")
	if err != nil {
		t.Fatal(err)
	}
	got, ok := tickets.take(token)
	if !ok || got.room != "room" || got.role != "gateway" {
		t.Fatalf("take: %+v %v", got, ok)
	}
	if _, ok := tickets.take(token); ok {
		t.Fatal("a ticket was used twice")
	}
	second, _ := tickets.issue("room", "client")
	now = now.Add(61 * time.Second)
	if _, ok := tickets.take(second); ok {
		t.Fatal("an expired ticket was accepted")
	}
	if _, ok := tickets.take("not-a-ticket"); ok {
		t.Fatal("an unknown ticket was accepted")
	}
}

func TestStoreRegistrationExpiryAndPersistence(t *testing.T) {
	dir := t.TempDir()
	path := filepath.Join(dir, "nested", "signaling.json")
	now := time.Unix(5000, 0)
	clock := func() time.Time { return now }
	store, err := openStore(path, time.Hour, 2, clock)
	if err != nil {
		t.Fatal(err)
	}
	room, secret := testPair(t)
	if err := store.Register(room, secret, "Phone"); err != nil {
		t.Fatal(err)
	}
	if err := store.Register(room, secret, "Phone"); !errors.Is(err, ErrRoomExists) {
		t.Fatalf("duplicate register: %v", err)
	}
	if err := store.Register("bad", secret, "Phone"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("invalid room: %v", err)
	}
	if _, err := store.Verify(room, testBytes(t, 32)); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("wrong secret: %v", err)
	}
	if _, err := store.Verify(room, secret); err != nil {
		t.Fatal(err)
	}

	info, err := os.Stat(path)
	if err != nil {
		t.Fatal(err)
	}
	if info.Mode().Perm() != 0o600 {
		t.Fatalf("store mode %o, want 600", info.Mode().Perm())
	}
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatal(err)
	}
	if strings.Contains(string(raw), secret) {
		t.Fatal("the store must keep only the secret's hash, never the secret")
	}
	if !strings.Contains(string(raw), room) || !strings.Contains(string(raw), `"secretHash"`) {
		t.Fatalf("store content: %s", raw)
	}
	var file storedFile
	if err := json.Unmarshal(raw, &file); err != nil || file.Version != 1 || len(file.Rooms) != 1 {
		t.Fatalf("stored file: %+v %v", file, err)
	}
	if file.Rooms[0].SecretHash == "" || len(file.Rooms[0].SecretHash) != 64 {
		t.Fatalf("secret hash: %+v", file.Rooms[0])
	}

	// Reopen from the same file: the room is still there.
	reopened, err := openStore(path, time.Hour, 2, clock)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := reopened.Verify(room, secret); err != nil {
		t.Fatalf("reopened verify: %v", err)
	}

	// The push token is metadata and is persisted.
	push := strings.Repeat("ab", 32)
	if err := store.SetClientPush(room, secret, "gateway", push); !errors.Is(err, ErrInvalid) {
		t.Fatalf("only the client role registers a push token: %v", err)
	}
	if err := store.SetClientPush(room, secret, "client", "zz"); !errors.Is(err, ErrInvalid) {
		t.Fatalf("bad push token: %v", err)
	}
	if err := store.SetClientPush(room, secret, "client", push); err != nil {
		t.Fatal(err)
	}
	if got, ok := store.Get(room); !ok || got.ClientPush != push {
		t.Fatalf("push metadata: %+v %v", got, ok)
	}

	// Rotation revokes the old secret.
	newSecret := testBytes(t, 32)
	if err := store.Rotate(room, secret, newSecret); err != nil {
		t.Fatal(err)
	}
	if _, err := store.Verify(room, secret); !errors.Is(err, ErrUnauthorized) {
		t.Fatalf("old secret after rotation: %v", err)
	}
	if _, err := store.Verify(room, newSecret); err != nil {
		t.Fatal(err)
	}
	if err := store.Rotate(room, newSecret, newSecret); !errors.Is(err, ErrInvalid) {
		t.Fatalf("rotating to the same secret: %v", err)
	}

	// Renew extends the expiry.
	now = now.Add(50 * time.Minute)
	if err := store.Renew(room, newSecret); err != nil {
		t.Fatal(err)
	}
	now = now.Add(50 * time.Minute)
	if _, err := store.Verify(room, newSecret); err != nil {
		t.Fatalf("renewed room expired early: %v", err)
	}

	// After expiry the room is gone and its id can be registered again.
	now = now.Add(2 * time.Hour)
	if _, err := store.Verify(room, newSecret); !errors.Is(err, ErrExpired) {
		t.Fatalf("expired room: %v", err)
	}
	if count := store.Count(); count != 0 {
		t.Fatalf("expired rooms still counted: %d", count)
	}
	if err := store.Register(room, testBytes(t, 32), "Phone again"); err != nil {
		t.Fatal(err)
	}

	// The room limit is enforced.
	secondRoom, secondSecret := testPair(t)
	if err := store.Register(secondRoom, secondSecret, "Second"); err != nil {
		t.Fatal(err)
	}
	thirdRoom, thirdSecret := testPair(t)
	if err := store.Register(thirdRoom, thirdSecret, "Third"); !errors.Is(err, ErrTooManyRooms) {
		t.Fatalf("room limit: %v", err)
	}
}

func TestStoreRejectsCorruptFile(t *testing.T) {
	path := filepath.Join(t.TempDir(), "signaling.json")
	if err := os.WriteFile(path, []byte("{not json"), 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := openStore(path, time.Hour, 10, time.Now); err == nil {
		t.Fatal("a corrupt store must not open silently")
	}
}

func TestDetectLicenseStillSeesTheTetherLicence(t *testing.T) {
	// The fork keeps Tether's MIT licence and NOTICE; a new file must not replace them.
	root := filepath.Join("..", "..")
	licence, err := os.ReadFile(filepath.Join(root, "LICENSE"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(strings.ToLower(string(licence)), "mit license") {
		t.Fatal("LICENSE is not the MIT licence")
	}
	notice, err := os.ReadFile(filepath.Join(root, "NOTICE"))
	if err != nil {
		t.Fatal(err)
	}
	if !strings.Contains(string(notice), "Tether") {
		t.Fatal("NOTICE lost Tether's attribution")
	}
}

func TestHexRoundTripOfSecretHash(t *testing.T) {
	_, secret := testPair(t)
	hash, err := hashSecret(secret)
	if err != nil {
		t.Fatal(err)
	}
	decoded, err := hex.DecodeString(hash)
	if err != nil || len(decoded) != 32 {
		t.Fatalf("secret hash is not 32 bytes hex: %v", err)
	}
}
