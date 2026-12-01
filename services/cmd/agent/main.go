// Command agent supervises a Nexus Paper server and manages its snapshots.
package main

import (
	"context"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"log/slog"
	"os"
	"os/exec"
	"os/signal"
	"runtime/debug"
	"syscall"

	"github.com/InfinityZ25/nexus/services/internal/agent"
)

var version string

const usage = `Usage:
  nexus-agent run -- <java command...>
  nexus-agent snapshot
  nexus-agent restore --key <snapshot object key> [--sha256 <digest>]
  nexus-agent version`

func main() {
	logger := slog.New(slog.NewJSONHandler(os.Stderr, nil))
	ctx, stop := signal.NotifyContext(context.Background(), syscall.SIGTERM, syscall.SIGINT)
	defer stop()
	if err := execute(ctx, os.Args[1:], logger); err != nil {
		logger.Error("nexus-agent failed", "error", err)
		var child *exec.ExitError
		if errors.As(err, &child) && child.ExitCode() > 0 {
			os.Exit(child.ExitCode())
		}
		os.Exit(1)
	}
}

func execute(ctx context.Context, args []string, logger *slog.Logger) error {
	if len(args) == 0 {
		return errors.New(usage)
	}
	switch args[0] {
	case "help", "-h", "--help":
		fmt.Println(usage)
		return nil
	case "version":
		if len(args) != 1 {
			return errors.New(usage)
		}
		fmt.Println("nexus-agent", buildVersion())
		return nil
	case "run":
		if len(args) < 3 || args[1] != "--" {
			return errors.New(usage)
		}
		cfg, err := agent.LoadConfig()
		if err != nil {
			return err
		}
		forward := make(chan os.Signal, 8)
		signal.Notify(forward, syscall.SIGHUP, syscall.SIGQUIT, syscall.SIGUSR1, syscall.SIGUSR2)
		defer signal.Stop(forward)
		err = agent.Run(ctx, cfg, args[2:], forward, logger)
		if ctx.Err() != nil && errors.Is(err, context.Canceled) {
			return nil
		}
		return err
	case "snapshot":
		if len(args) != 1 {
			return errors.New(usage)
		}
		cfg, err := agent.LoadConfig()
		if err != nil {
			return err
		}
		ref, err := agent.Snapshot(ctx, cfg, logger)
		if err != nil {
			return err
		}
		return json.NewEncoder(os.Stdout).Encode(ref)
	case "restore":
		options := flag.NewFlagSet("restore", flag.ContinueOnError)
		key := options.String("key", "", "snapshot object key")
		sha := options.String("sha256", "", "expected SHA-256 of a historical snapshot")
		if err := options.Parse(args[1:]); err != nil {
			if errors.Is(err, flag.ErrHelp) {
				return nil
			}
			return err
		}
		if *key == "" || options.NArg() != 0 {
			return errors.New(usage)
		}
		cfg, err := agent.LoadConfig()
		if err != nil {
			return err
		}
		return agent.Restore(ctx, cfg, *key, *sha, logger)
	default:
		return errors.New(usage)
	}
}

func buildVersion() string {
	if version != "" {
		return version
	}
	if info, ok := debug.ReadBuildInfo(); ok {
		for _, setting := range info.Settings {
			if setting.Key == "vcs.revision" {
				return setting.Value
			}
		}
	}
	return "devel"
}
