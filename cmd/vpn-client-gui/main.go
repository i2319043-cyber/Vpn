package main

import (
	"context"
	"flag"
	"log"
	"net/http"
	"os"
	"os/signal"
	"syscall"
	"time"

	"github.com/i2319043-cyber/Vpn/internal/clientapp"
)

func main() {
	var (
		httpAddr        = flag.String("http", "127.0.0.1:8081", "HTTP address for Client App UI / Interactive Android Shell (loopback by default)")
		controlPlaneURL = flag.String("control-plane", "http://127.0.0.1:8080", "Control Plane base URL for subscription manifest lookup")
	)
	flag.Parse()

	daemon := clientapp.NewAppDaemon(*controlPlaneURL)
	defer daemon.Close()

	srv := &http.Server{
		Addr:              *httpAddr,
		Handler:           daemon.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		ReadTimeout:       30 * time.Second,
		IdleTimeout:       60 * time.Second,
	}

	go func() {
		log.Printf("AstraVPN Client App UI listening on http://%s (Control Plane: %s)", *httpAddr, *controlPlaneURL)
		if err := srv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("Client App HTTP error: %v", err)
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = srv.Shutdown(ctx)
}
