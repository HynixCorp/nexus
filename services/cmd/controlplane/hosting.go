package main

import (
	"fmt"
	"os"

	cp "github.com/HynixCorp/nexus/services/internal/controlplane"
	"github.com/nats-io/nats.go"
)

func configureHosting(service *cp.Service, broker *nats.Conn) error {
	filename := os.Getenv("NEXUS_HOSTING_CONFIG")
	if filename == "" {
		return nil
	}
	config, err := cp.LoadHostingConfig(filename)
	if err != nil {
		return fmt.Errorf("load hosting policy: %w", err)
	}
	return service.UseHosting(config, os.Getenv("NEXUS_HOSTING_PUBLIC_S3"), broker)
}
