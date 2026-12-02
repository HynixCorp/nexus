package agent

import (
	"bytes"
	"errors"
	"fmt"
	"log/slog"
	"net"
	"net/http"
	"net/http/httputil"
	"net/url"
	"os"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
)

// localControlPlane is where Paper reaches the control plane when the agent
// relays its requests. It is the AgentLocalService listener.
const localControlPlane = "http://127.0.0.1:9100"

// tokenFile serves the pod's current control-plane token. The operator
// projects the token Secret as a file that follows renewals and rotations,
// while the environment only holds the token the container started with.
type tokenFile struct {
	path    string
	refresh time.Duration

	mu    sync.Mutex
	token string
	read  time.Time
}

// current returns the newest readable token. A missing or empty file keeps the
// previous value, which starts as the token from the container environment.
func (f *tokenFile) current() string {
	f.mu.Lock()
	defer f.mu.Unlock()
	if now := time.Now(); f.read.IsZero() || now.Sub(f.read) >= f.refresh {
		f.read = now
		if raw, err := os.ReadFile(f.path); err == nil {
			if token := string(bytes.TrimSpace(raw)); token != "" {
				f.token = token
			}
		}
	}
	return f.token
}

// controlPlaneRelay forwards Paper's control-plane requests and signs each one
// with the current token. Paper keeps the credentials it read at startup for
// its whole lifetime, so without the relay a renewed token would only take
// effect on the next boot.
func controlPlaneRelay(cfg Config, logger *slog.Logger) (http.Handler, error) {
	path := os.Getenv(workload.TokenFileVariable)
	if path == "" || cfg.Identity.ControlplaneUrl == "" {
		return nil, nil
	}
	upstream, err := url.Parse(cfg.Identity.ControlplaneUrl)
	if err != nil || upstream.Host == "" || (upstream.Scheme != "http" && upstream.Scheme != "https") {
		return nil, errors.New("NEXUS_CONTROLPLANE_URL must be an HTTP(S) URL to relay control-plane requests")
	}
	if upstream.String() == localControlPlane {
		return nil, fmt.Errorf("NEXUS_CONTROLPLANE_URL must not point at the agent's own listener")
	}
	return newControlPlaneRelay(upstream, &tokenFile{path: path, refresh: 5 * time.Second, token: cfg.ControlToken}, logger), nil
}

// relayControlPlane enables the relay when the pod's token is delivered as a
// file and points Paper at it. Paper and its plugins read the control-plane URL
// from the agent's identity and from the environment the child process inherits.
func (s *localService) relayControlPlane(cfg Config, logger *slog.Logger) error {
	handler, err := controlPlaneRelay(cfg, logger)
	if err != nil {
		return err
	}
	if cfg.Identity.ControlplaneUrl != "" {
		s.matchTokens = &tokenFile{token: cfg.ControlToken}
		if relayed, ok := handler.(*relay); ok {
			s.matchTokens = relayed.tokens
		}
		httpClient := &http.Client{Timeout: 5 * time.Second, CheckRedirect: func(*http.Request, []*http.Request) error {
			return http.ErrUseLastResponse
		}}
		s.matchReporter = connect.NewClient[pb.MatchResultEvent, pb.ReportMatchResultResponse](httpClient,
			strings.TrimRight(cfg.Identity.ControlplaneUrl, "/")+matchresult.Procedure)
		s.sessionReporter = connect.NewClient[pb.SessionResultReport, pb.ReportSessionResultResponse](httpClient,
			strings.TrimRight(cfg.Identity.ControlplaneUrl, "/")+sessionresult.Procedure)
	}
	if handler == nil {
		return nil
	}
	if err := os.Setenv("NEXUS_CONTROLPLANE_URL", localControlPlane); err != nil {
		return err
	}
	if s.identity.ControlplaneUrl != "" {
		s.identity.ControlplaneUrl = localControlPlane
	}
	s.identity.ControlplaneToken = ""
	s.controlPlane = handler
	return nil
}

// relay is the reverse proxy and the token source it signs requests with.
type relay struct {
	httputil.ReverseProxy
	tokens *tokenFile
}

func newControlPlaneRelay(upstream *url.URL, tokens *tokenFile, logger *slog.Logger) http.Handler {
	return &relay{tokens: tokens, ReverseProxy: httputil.ReverseProxy{
		Rewrite: func(r *httputil.ProxyRequest) {
			r.SetURL(upstream)
			r.Out.Host = upstream.Host
			// Whatever Paper sent is replaced: only the agent's token is current.
			r.Out.Header.Del("Authorization")
			if token := tokens.current(); token != "" {
				r.Out.Header.Set("Authorization", "Bearer "+token)
			}
		},
		Transport: &http.Transport{
			DialContext:           (&net.Dialer{Timeout: 3 * time.Second, KeepAlive: 30 * time.Second}).DialContext,
			ResponseHeaderTimeout: 10 * time.Second, IdleConnTimeout: time.Minute, MaxIdleConnsPerHost: 8,
		},
		ErrorHandler: func(w http.ResponseWriter, r *http.Request, err error) {
			logger.Debug("control-plane relay failed", "path", r.URL.Path, "error", err)
			http.Error(w, "control plane is unreachable", http.StatusBadGateway)
		},
	}}
}
