package nexusctl

import (
	"context"
	"errors"
	"flag"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strings"
	"time"

	"connectrpc.com/connect"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"google.golang.org/protobuf/proto"
)

const usage = `Usage: nexusctl [global options] <command>

Commands:
  servers list|get|create|start|stop|delete|resolve
  realms list|status
  templates list
  queues [list]
  players roles get|set
  staff list
  growth analytics|announce|delete-player-data
  tournaments list|get|create|dispute|resolve
  events list|put
  economy verify-ledger (direct, read-only, uses NEXUS_DATABASE_URL)
  economy grant|revoke|adjust|payouts
  economy stripe bootstrap
  progression season start|end
  progression grant-xp|reset|review-ranked|remove-best-stat
  tokens mint|keygen

Use <command> -h for command options. Put options before positional arguments.
Global options (also accepted on individual commands):
  -url URL       Control-plane URL (default NEXUS_CONTROLPLANE_URL or http://127.0.0.1:8080)
  -o table|json  Output format (default table)
  -timeout 15s   API request timeout
API authentication uses the NEXUS_TOKEN environment variable.
`

type options struct {
	baseURL string
	output  string
	timeout time.Duration
}

func (o *options) flags(flags *flag.FlagSet) {
	flags.StringVar(&o.baseURL, "url", o.baseURL, "control-plane URL")
	flags.StringVar(&o.output, "o", o.output, "output format (table or json)")
	flags.DurationVar(&o.timeout, "timeout", o.timeout, "API request timeout")
}

type api struct {
	tournaments nexusv1connect.TournamentServiceClient
	server      nexusv1connect.ServerServiceClient
	template    nexusv1connect.TemplateServiceClient
	queue       nexusv1connect.MatchmakingServiceClient
	player      nexusv1connect.PlayerServiceClient
	growth      nexusv1connect.GrowthServiceClient
	economy     nexusv1connect.EconomyServiceClient
	progression nexusv1connect.ProgressionServiceClient
}

type operation func(context.Context, api) (proto.Message, error)

type command struct {
	flags *flag.FlagSet
	name  string
}

func (c command) positional(want int) error {
	if c.flags.NArg() != want {
		return fmt.Errorf("%s expects %d positional argument(s); run with -h for usage", c.name, want)
	}
	return nil
}

func (c command) arg() string { return c.flags.Arg(0) }

func newCommand(name, suffix string, opts *options, stderr io.Writer) command {
	flags := flag.NewFlagSet(name, flag.ContinueOnError)
	flags.SetOutput(stderr)
	flags.Usage = func() {
		fmt.Fprintf(stderr, "Usage: nexusctl %s [options]%s\n", name, suffix)
		flags.PrintDefaults()
	}
	opts.flags(flags)
	return command{flags: flags, name: name}
}

// Run executes one CLI invocation and writes results to stdout.
func Run(ctx context.Context, args []string, stdout, stderr io.Writer) error {
	opts := options{baseURL: os.Getenv("NEXUS_CONTROLPLANE_URL"), output: "table", timeout: 15 * time.Second}
	if opts.baseURL == "" {
		opts.baseURL = "http://127.0.0.1:8080"
	}
	flags := flag.NewFlagSet("nexusctl", flag.ContinueOnError)
	flags.SetOutput(stderr)
	flags.Usage = func() { fmt.Fprint(stderr, usage) }
	opts.flags(flags)
	if err := flags.Parse(args); err != nil {
		return helpOrError(err)
	}
	args = flags.Args()
	if len(args) == 0 || args[0] == "help" {
		_, err := io.WriteString(stdout, usage)
		return err
	}

	name, args := commandName(args)
	if len(args) > 0 && (args[0] == "-h" || args[0] == "--help") && !strings.Contains(name, " ") && name != "queues" {
		_, err := io.WriteString(stdout, usage)
		return err
	}
	switch name {
	case "economy verify-ledger":
		return helpOrError(runVerifyLedger(ctx, newCommand(name, "", &opts, stderr), args, &opts, stdout))
	case "tokens mint":
		return helpOrError(runMint(newCommand(name, "", &opts, stderr), args, &opts, stdout))
	case "tokens keygen":
		return helpOrError(runKeygen(newCommand(name, "", &opts, stderr), args))
	case "economy stripe bootstrap":
		return helpOrError(runStripeBootstrap(ctx, args, opts.timeout, stdout, stderr))
	}
	c, prepare := apiCommand(name, &opts, stderr)
	if prepare == nil {
		c, prepare = economyCommand(name, &opts, stderr)
	}
	if prepare == nil {
		c, prepare = progressionCommand(name, &opts, stderr)
	}
	if prepare == nil {
		return fmt.Errorf("unknown command %q; run nexusctl -h for usage", name)
	}
	var confirmed *bool
	switch name {
	case "servers delete", "growth delete-player-data", "progression reset", "progression remove-best-stat", "progression season end":
		confirmed = c.flags.Bool("confirm", false, "confirm this irreversible operation")
	}
	call, err := prepare(c, args)
	if err != nil {
		return helpOrError(err)
	}
	if confirmed != nil && !*confirmed {
		return fmt.Errorf("%s requires -confirm before the target", name)
	}
	if err := validateOutput(opts.output); err != nil {
		return err
	}
	clients, err := newAPI(opts, os.Getenv("NEXUS_TOKEN"))
	if err != nil {
		return err
	}
	result, err := call(ctx, clients)
	if err != nil {
		return err
	}
	return printResponse(stdout, opts.output, result)
}

func commandName(args []string) (string, []string) {
	group, args := args[0], args[1:]
	switch group {
	case "economy", "progression":
		if len(args) > 1 && !strings.HasPrefix(args[1], "-") &&
			(group == "economy" && args[0] == "stripe" || group == "progression" && args[0] == "season") {
			return group + " " + args[0] + " " + args[1], args[2:]
		}
		fallthrough
	case "servers", "realms", "templates", "tokens", "queues", "staff", "growth", "tournaments", "events":
		if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
			return group + " " + args[0], args[1:]
		}
	case "players":
		// "players roles get|set" is a three-word command.
		if len(args) > 1 && args[0] == "roles" && !strings.HasPrefix(args[1], "-") {
			return "players roles " + args[1], args[2:]
		}
		if len(args) > 0 && !strings.HasPrefix(args[0], "-") {
			return group + " " + args[0], args[1:]
		}
	}
	return group, args
}

func helpOrError(err error) error {
	if errors.Is(err, flag.ErrHelp) {
		return nil
	}
	return err
}

func validateOutput(output string) error {
	if output != "table" && output != "json" {
		return fmt.Errorf("invalid -o %q (expected table or json)", output)
	}
	return nil
}

func newAPI(o options, token string) (api, error) {
	endpoint, err := url.Parse(o.baseURL)
	if err != nil || endpoint.Hostname() == "" || (endpoint.Scheme != "http" && endpoint.Scheme != "https") ||
		endpoint.User != nil || endpoint.RawQuery != "" || endpoint.ForceQuery || endpoint.Fragment != "" {
		return api{}, errors.New("-url must be an HTTP(S) URL without credentials, query, or fragment")
	}
	if o.timeout <= 0 {
		return api{}, errors.New("-timeout must be positive")
	}
	if strings.TrimSpace(token) == "" {
		return api{}, errors.New("NEXUS_TOKEN is required for API commands")
	}
	client := &http.Client{
		Timeout: o.timeout,
		CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}
	auth := connect.WithInterceptors(connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, request connect.AnyRequest) (connect.AnyResponse, error) {
			request.Header().Set("Authorization", "Bearer "+strings.TrimSpace(token))
			return next(ctx, request)
		}
	}))
	return api{
		server:      nexusv1connect.NewServerServiceClient(client, o.baseURL, auth),
		template:    nexusv1connect.NewTemplateServiceClient(client, o.baseURL, auth),
		queue:       nexusv1connect.NewMatchmakingServiceClient(client, o.baseURL, auth),
		player:      nexusv1connect.NewPlayerServiceClient(client, o.baseURL, auth),
		growth:      nexusv1connect.NewGrowthServiceClient(client, o.baseURL, auth),
		economy:     nexusv1connect.NewEconomyServiceClient(client, o.baseURL, auth),
		tournaments: nexusv1connect.NewTournamentServiceClient(client, o.baseURL, auth),
		progression: nexusv1connect.NewProgressionServiceClient(client, o.baseURL, auth),
	}, nil
}
