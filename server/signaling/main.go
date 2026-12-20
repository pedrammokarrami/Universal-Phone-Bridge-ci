package main

import (
	"context"
	"errors"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"
)

func main() {
	cfg, err := loadConfig(os.Getenv)
	if err != nil {
		slog.Error("configuration", "err", err)
		os.Exit(2)
	}
	logger := slog.New(slog.NewTextHandler(os.Stderr, &slog.HandlerOptions{Level: slog.LevelInfo}))
	store, err := openStore(cfg.DataFile, cfg.RoomTTL, cfg.MaxRooms, time.Now)
	if err != nil {
		logger.Error("open store", "err", err)
		os.Exit(1)
	}
	apns, err := newAPNS(cfg, time.Now)
	if err != nil {
		logger.Error("APNs configuration", "err", err)
		os.Exit(2)
	}
	app := newServer(cfg, store, apns, logger, time.Now)
	httpServer := &http.Server{
		Addr:              cfg.Addr,
		Handler:           app.handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	go func() {
		// Expired rooms lose their connected sockets, not just their next reconnect.
		ticker := time.NewTicker(5 * time.Minute)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				app.pruneRooms()
			case <-ctx.Done():
				return
			}
		}
	}()

	go func() {
		logger.Info("tether signaling listening", "addr", cfg.Addr, "httpsOnly", !cfg.AllowInsecure, "turn", len(cfg.TurnURLs) > 0, "apns", apns != nil)
		if err := httpServer.ListenAndServe(); err != nil && !errors.Is(err, http.ErrServerClosed) {
			logger.Error("listen", "err", err)
			stop()
		}
	}()

	<-ctx.Done()
	shutdownCtx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
	defer cancel()
	_ = httpServer.Shutdown(shutdownCtx)
	app.close()
}
