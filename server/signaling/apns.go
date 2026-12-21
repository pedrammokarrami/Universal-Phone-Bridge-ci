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
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"
)

// APNS sends a PushKit wake push. The payload carries only the room id: never an
// SMS, a call or audio. A push is only a wake-up, never a call by itself
// (protocol/REMOTE.md §3.2).
type APNS struct {
	key     *ecdsa.PrivateKey
	keyID   string
	teamID  string
	topic   string
	host    string
	client  *http.Client
	now     func() time.Time
	wakeAge time.Duration

	mu       sync.Mutex
	jwt      string
	jwtUntil time.Time
}

func newAPNS(cfg Config, now func() time.Time) (*APNS, error) {
	if cfg.APNSKeyFile == "" {
		return nil, nil
	}
	if now == nil {
		now = time.Now
	}
	data, err := os.ReadFile(cfg.APNSKeyFile)
	if err != nil {
		return nil, fmt.Errorf("read APNs key: %w", err)
	}
	block, _ := pem.Decode(data)
	if block == nil {
		return nil, errors.New("the APNs key is not PEM")
	}
	parsed, err := x509.ParsePKCS8PrivateKey(block.Bytes)
	if err != nil {
		return nil, fmt.Errorf("parse APNs key: %w", err)
	}
	key, ok := parsed.(*ecdsa.PrivateKey)
	if !ok || key.Curve != elliptic.P256() {
		return nil, errors.New("the APNs key must be a P-256 ECDSA key")
	}
	topic := cfg.APNSTopic
	if !strings.HasSuffix(topic, ".voip") {
		topic += ".voip"
	}
	host := "https://api.push.apple.com"
	if !cfg.APNSProduction {
		host = "https://api.sandbox.push.apple.com"
	}
	transport := http.DefaultTransport.(*http.Transport).Clone()
	transport.ForceAttemptHTTP2 = true
	return &APNS{
		key: key, keyID: cfg.APNSKeyID, teamID: cfg.APNSTeamID, topic: topic, host: host,
		client: &http.Client{Transport: transport, Timeout: 8 * time.Second},
		now:    now, wakeAge: 50 * time.Minute,
	}, nil
}

func base64URL(data []byte) string {
	return base64.RawURLEncoding.EncodeToString(data)
}

// apnsJWT builds the ES256 provider token APNs expects (valid at most one hour).
func (a *APNS) apnsJWT() (string, error) {
	now := a.now()
	a.mu.Lock()
	if a.jwt != "" && now.Before(a.jwtUntil) {
		token := a.jwt
		a.mu.Unlock()
		return token, nil
	}
	a.mu.Unlock()

	header, err := json.Marshal(struct {
		Alg string `json:"alg"`
		Kid string `json:"kid"`
	}{Alg: "ES256", Kid: a.keyID})
	if err != nil {
		return "", err
	}
	claims, err := json.Marshal(struct {
		Iss string `json:"iss"`
		Iat int64  `json:"iat"`
	}{Iss: a.teamID, Iat: now.Unix()})
	if err != nil {
		return "", err
	}
	signingInput := base64URL(header) + "." + base64URL(claims)
	digest := sha256.Sum256([]byte(signingInput))
	r, s, err := ecdsa.Sign(rand.Reader, a.key, digest[:])
	if err != nil {
		return "", err
	}
	signature := make([]byte, 64)
	r.FillBytes(signature[:32])
	s.FillBytes(signature[32:])
	token := signingInput + "." + base64URL(signature)

	a.mu.Lock()
	a.jwt = token
	a.jwtUntil = now.Add(a.wakeAge)
	a.mu.Unlock()
	return token, nil
}

func apnsPayload(room string) []byte {
	// Fixed field order, so the bytes are stable for tests.
	return []byte(`{"aps":{"content-available":1},"tether":{"room":"` + room + `"}}`)
}

// Push sends one VoIP wake to the registered PushKit token.
func (a *APNS) Push(ctx context.Context, token, room string) error {
	if a == nil {
		return errors.New("apns not configured")
	}
	if !validPushToken(token) || !validRoom(room) {
		return errors.New("invalid push token or room")
	}
	jwt, err := a.apnsJWT()
	if err != nil {
		return err
	}
	endpoint := a.host + "/3/device/" + token
	payload := apnsPayload(room)
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(payload))
	if err != nil {
		return err
	}
	req.Header.Set("authorization", "bearer "+jwt)
	req.Header.Set("apns-topic", a.topic)
	req.Header.Set("apns-push-type", "voip")
	req.Header.Set("apns-priority", "10")
	req.Header.Set("apns-expiration", fmt.Sprintf("%d", a.now().Add(30*time.Second).Unix()))
	req.Header.Set("content-type", "application/json")
	response, err := a.client.Do(req)
	if err != nil {
		// net/http wraps the request URL in its error and the URL holds the device token: keep only the cause.
		var urlErr *url.Error
		if errors.As(err, &urlErr) && urlErr.Err != nil {
			return fmt.Errorf("APNs request failed: %w", urlErr.Err)
		}
		return errors.New("APNs request failed")
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		body, _ := io.ReadAll(io.LimitReader(response.Body, 1024))
		return fmt.Errorf("APNs answered %d: %s", response.StatusCode, strings.TrimSpace(string(body)))
	}
	return nil
}
