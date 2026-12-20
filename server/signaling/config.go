package main

import (
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"
)

// Config is everything the signaling server reads from its environment.
type Config struct {
	Addr           string
	DataFile       string
	AllowInsecure  bool
	TrustProxy     bool
	RoomTTL        time.Duration
	MaxRooms       int
	RatePerMinute  int
	TurnSecret     string
	TurnURLs       []string
	StunURLs       []string
	TurnTTL        time.Duration
	APNSKeyFile    string
	APNSKeyID      string
	APNSTeamID     string
	APNSTopic      string
	APNSProduction bool
}

func envOr(getenv func(string) string, key, fallback string) string {
	if value := strings.TrimSpace(getenv(key)); value != "" {
		return value
	}
	return fallback
}

func envInt(getenv func(string) string, key string, fallback int) (int, error) {
	raw := strings.TrimSpace(getenv(key))
	if raw == "" {
		return fallback, nil
	}
	value, err := strconv.Atoi(raw)
	if err != nil || value < 0 {
		return 0, fmt.Errorf("%s must be a non-negative integer", key)
	}
	return value, nil
}

func listEnv(getenv func(string) string, key string) []string {
	var out []string
	for _, item := range strings.Split(getenv(key), ",") {
		if item = strings.TrimSpace(item); item != "" {
			out = append(out, item)
		}
	}
	return out
}

func loadConfig(getenv func(string) string) (Config, error) {
	cfg := Config{}
	port := envOr(getenv, "PORT", "8080")
	cfg.Addr = envOr(getenv, "SIGNALING_ADDR", ":"+port)
	cfg.DataFile = envOr(getenv, "DATA_FILE", "/data/signaling.json")
	cfg.AllowInsecure = envOr(getenv, "ALLOW_INSECURE", "0") == "1"
	cfg.TrustProxy = envOr(getenv, "TRUST_PROXY", "0") == "1"

	hours, err := envInt(getenv, "ROOM_TTL_HOURS", 720)
	if err != nil {
		return cfg, err
	}
	if hours < 1 || hours > 8760 {
		return cfg, errors.New("ROOM_TTL_HOURS must be between 1 and 8760")
	}
	cfg.RoomTTL = time.Duration(hours) * time.Hour

	if cfg.MaxRooms, err = envInt(getenv, "MAX_ROOMS", 20000); err != nil {
		return cfg, err
	}
	if cfg.MaxRooms < 1 || cfg.MaxRooms > 1_000_000 {
		return cfg, errors.New("MAX_ROOMS must be between 1 and 1000000")
	}
	if cfg.RatePerMinute, err = envInt(getenv, "RATE_PER_MINUTE", 60); err != nil {
		return cfg, err
	}
	if cfg.RatePerMinute < 1 || cfg.RatePerMinute > 100000 {
		return cfg, errors.New("RATE_PER_MINUTE must be between 1 and 100000")
	}

	cfg.TurnSecret = strings.TrimSpace(getenv("TURN_SECRET"))
	cfg.TurnURLs = listEnv(getenv, "TURN_URLS")
	cfg.StunURLs = listEnv(getenv, "STUN_URLS")
	for _, url := range cfg.TurnURLs {
		if !strings.HasPrefix(url, "turn:") && !strings.HasPrefix(url, "turns:") {
			return cfg, errors.New("TURN_URLS entries must start with turn: or turns:")
		}
	}
	for _, url := range cfg.StunURLs {
		if !strings.HasPrefix(url, "stun:") && !strings.HasPrefix(url, "stuns:") {
			return cfg, errors.New("STUN_URLS entries must start with stun: or stuns:")
		}
	}
	if cfg.TurnSecret != "" && len(cfg.TurnURLs) == 0 {
		return cfg, errors.New("TURN_SECRET needs at least one TURN_URLS entry")
	}
	seconds, err := envInt(getenv, "TURN_TTL_SECONDS", 3600)
	if err != nil {
		return cfg, err
	}
	if seconds < 60 || seconds > 86400 {
		return cfg, errors.New("TURN_TTL_SECONDS must be between 60 and 86400")
	}
	cfg.TurnTTL = time.Duration(seconds) * time.Second

	cfg.APNSKeyFile = strings.TrimSpace(getenv("APNS_KEY_FILE"))
	cfg.APNSKeyID = strings.TrimSpace(getenv("APNS_KEY_ID"))
	cfg.APNSTeamID = strings.TrimSpace(getenv("APNS_TEAM_ID"))
	cfg.APNSTopic = strings.TrimSpace(getenv("APNS_TOPIC"))
	cfg.APNSProduction = envOr(getenv, "APNS_ENV", "production") != "sandbox"
	apnsValues := []string{cfg.APNSKeyFile, cfg.APNSKeyID, cfg.APNSTeamID, cfg.APNSTopic}
	apnsSet := 0
	for _, value := range apnsValues {
		if value != "" {
			apnsSet++
		}
	}
	if apnsSet > 0 && apnsSet < len(apnsValues) {
		return cfg, errors.New("APNS_KEY_FILE, APNS_KEY_ID, APNS_TEAM_ID and APNS_TOPIC must be set together")
	}
	return cfg, nil
}
