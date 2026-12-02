package agent

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"math"
	"net"
	"net/http"
	"os"
	"sync"
	"sync/atomic"
	"time"

	"connectrpc.com/connect"
	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/prometheus/client_golang/prometheus"
	"github.com/prometheus/client_golang/prometheus/promhttp"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

type shutdownRequest struct {
	delay  time.Duration
	reason string
}

type localService struct {
	snapshots       quiesce
	identity        *pb.ServerIdentity
	address         *pb.Address
	events          *eventBus
	matchReporter   *connect.Client[pb.MatchResultEvent, pb.ReportMatchResultResponse]
	sessionReporter *connect.Client[pb.SessionResultReport, pb.ReportSessionResultResponse]
	matchTokens     *tokenFile
	// controlPlane relays Paper's control-plane requests when the pod's token
	// is delivered as a renewable file. It is nil otherwise.
	controlPlane http.Handler

	latest                        atomic.Pointer[pb.ServerHeartbeatEvent]
	active                        atomic.Bool
	ready                         atomic.Bool
	drain                         atomic.Bool
	drainMu                       sync.Mutex
	requestID, deliveredID, ackID string
	recycle                       atomic.Bool
	stopping                      atomic.Bool
	changed                       chan struct{}
	requests                      chan shutdownRequest
}

func newLocal(cfg Config, address string, bus *eventBus) *localService {
	return &localService{
		identity: cfg.LocalIdentity(), address: &pb.Address{Host: address, Port: minecraftPort}, events: bus,
		changed: make(chan struct{}, 1), requests: make(chan shutdownRequest, 1),
	}
}

func (s *localService) Identify(_ context.Context, _ *connect.Request[pb.IdentifyRequest]) (*connect.Response[pb.IdentifyResponse], error) {
	return connect.NewResponse(&pb.IdentifyResponse{Identity: s.identity}), nil
}

func (s *localService) Heartbeat(_ context.Context, request *connect.Request[pb.HeartbeatRequest]) (*connect.Response[pb.HeartbeatResponse], error) {
	heartbeat := request.Msg.GetHeartbeat()
	if heartbeat == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("heartbeat is required"))
	}
	if !s.active.Load() {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("Paper is not running"))
	}
	_, validGameState := pb.GameState_name[int32(heartbeat.GameState)]
	if !validGameState || math.IsNaN(heartbeat.Tps) || math.IsInf(heartbeat.Tps, 0) ||
		math.IsNaN(heartbeat.Mspt) || math.IsInf(heartbeat.Mspt, 0) ||
		heartbeat.MaxPlayers < 0 || heartbeat.OpenSlots < 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("invalid heartbeat values"))
	}
	id := s.identity
	s.drainMu.Lock()
	defer s.drainMu.Unlock()
	draining := s.draining()
	s.ackID = ""
	if draining && s.deliveredID == s.requestID && heartbeat.GetMetadata()["nexus.drainClosed"] == "true" && heartbeat.OpenSlots == 0 && len(heartbeat.Players) == 0 {
		s.ackID = s.requestID
	}
	s.deliveredID = s.requestID
	s.latest.Store(&pb.ServerHeartbeatEvent{
		ServerId: id.ServerId, Kind: id.Kind, GameType: id.GameType, Fleet: id.Fleet, Region: id.Region,
		Address: s.address, At: timestamppb.Now(), Heartbeat: heartbeat,
	})
	wake(s.changed)
	s.events.heartbeat()
	return connect.NewResponse(&pb.HeartbeatResponse{DrainRequested: draining}), nil
}

func (s *localService) ReportMatchResult(ctx context.Context, request *connect.Request[pb.ReportMatchResultRequest]) (*connect.Response[pb.ReportMatchResultResponse], error) {
	if request.Msg.GetResult() == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("result is required"))
	}
	if s.matchReporter == nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("verified match intake is unavailable"))
	}
	token := s.matchTokens.current()
	if token == "" && s.identity.Kind == pb.ServerKind_SERVER_KIND_PERSISTENT {
		// Persistent workloads without a credential have no match intake scope.
		return connect.NewResponse(&pb.ReportMatchResultResponse{}), nil
	}
	result := request.Msg.GetResult()
	if !result.GetFinishedAt().IsValid() {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("match completion time is required"))
	}
	report := connect.NewRequest(&pb.MatchResultEvent{ServerId: s.identity.ServerId, Result: result, At: result.FinishedAt})
	report.Header().Set("Authorization", "Bearer "+token)
	_, err := s.matchReporter.CallUnary(ctx, report)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&pb.ReportMatchResultResponse{}), nil
}

// ReportSessionResult binds the completed window to this agent's workload.
func (s *localService) ReportSessionResult(ctx context.Context, request *connect.Request[pb.ReportSessionResultRequest]) (*connect.Response[pb.ReportSessionResultResponse], error) {
	if request.Msg.GetResult() == nil {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("session result is required"))
	}
	if s.sessionReporter == nil {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("session result intake is unavailable"))
	}
	token := s.matchTokens.current()
	if token == "" {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("the workload credential is not available"))
	}
	report := connect.NewRequest(&pb.SessionResultReport{ServerId: s.identity.ServerId, Result: request.Msg.Result})
	report.Header().Set("Authorization", "Bearer "+token)
	response, err := s.sessionReporter.CallUnary(ctx, report)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response.Msg), nil
}

func (s *localService) RequestShutdown(_ context.Context, request *connect.Request[pb.RequestShutdownRequest]) (*connect.Response[pb.RequestShutdownResponse], error) {
	msg := request.Msg
	if msg.GetDelaySeconds() < 0 {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("delay_seconds must be nonnegative"))
	}
	if !s.active.Load() || s.stopping.Load() {
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("Paper is not accepting shutdown requests"))
	}
	if s.recycle.CompareAndSwap(false, true) {
		s.requests <- shutdownRequest{delay: time.Duration(msg.DelaySeconds) * time.Second, reason: msg.Reason}
		s.events.heartbeat()
	}
	return connect.NewResponse(&pb.RequestShutdownResponse{}), nil
}

func (s *localService) setRequest(drain bool, id string) {
	s.drainMu.Lock()
	defer s.drainMu.Unlock()
	if !drain {
		id = ""
	}
	if s.requestID != id {
		s.ackID = ""
		s.deliveredID = ""
		s.requestID = id
	}
	s.setDrain(drain)
}

func (s *localService) setDrain(value bool) {
	if s.drain.Swap(value) != value {
		wake(s.changed)
		s.events.heartbeat()
	}
}

func (s *localService) draining() bool {
	return s.drain.Load() || s.recycle.Load() || s.stopping.Load()
}

func (s *localService) event() *pb.ServerHeartbeatEvent {
	event := s.latest.Load()
	if event != nil && s.draining() && event.Heartbeat.OpenSlots != 0 {
		event = proto.CloneOf(event)
		event.Heartbeat.OpenSlots = 0
	}
	return event
}

func (s *localService) isReady() bool {
	event := s.latest.Load()
	return s.ready.Load() && !s.draining() && event != nil && time.Since(event.At.AsTime()) < 30*time.Second
}

type metrics struct {
	registry *prometheus.Registry
	duration *prometheus.HistogramVec
	bytes    *prometheus.CounterVec
	outcomes *prometheus.CounterVec
}

func newMetrics(service *localService) *metrics {
	m := &metrics{
		registry: prometheus.NewRegistry(),
		outcomes: prometheus.NewCounterVec(prometheus.CounterOpts{Name: "nexus_agent_snapshot_operations_total", Help: "Completed snapshot operations by outcome."}, []string{"operation", "result"}),
		duration: prometheus.NewHistogramVec(prometheus.HistogramOpts{
			Name: "nexus_agent_snapshot_duration_seconds", Help: "Elapsed time for snapshot operations.",
			Buckets: []float64{.1, 1, 5, 15, 30, 60, 120, 300, 600},
		}, []string{"operation"}),
		bytes: prometheus.NewCounterVec(prometheus.CounterOpts{
			Name: "nexus_agent_snapshot_bytes_total", Help: "Compressed bytes successfully transferred.",
		}, []string{"operation"}),
	}
	m.registry.MustRegister(m.duration, m.bytes, m.outcomes)
	for _, op := range []string{"restore", "hibernate", "recovery", "backup"} {
		for _, result := range []string{"success", "failure"} {
			m.outcomes.WithLabelValues(op, result)
		}
	}
	for _, gauge := range []struct {
		name, help string
		value      func(*pb.InstanceHeartbeat) float64
	}{
		{"tps", "Paper ticks per second.", (*pb.InstanceHeartbeat).GetTps},
		{"mspt", "Paper milliseconds per tick.", (*pb.InstanceHeartbeat).GetMspt},
		{"players", "Online Paper players.", func(h *pb.InstanceHeartbeat) float64 { return float64(len(h.GetPlayers())) }},
	} {
		m.registry.MustRegister(prometheus.NewGaugeFunc(prometheus.GaugeOpts{
			Name: "nexus_agent_" + gauge.name, Help: gauge.help,
		}, func() float64 {
			return gauge.value(service.latest.Load().GetHeartbeat())
		}))
	}
	return m
}

func (m *metrics) record(operation string, start time.Time, bytes int64, err error) {
	result := "success"
	if err != nil {
		result = "failure"
	}
	m.outcomes.WithLabelValues(operation, result).Inc()
	m.duration.WithLabelValues(operation).Observe(time.Since(start).Seconds())
	m.bytes.WithLabelValues(operation).Add(float64(bytes))
}

func startEndpoints(service *localService, m *metrics, logger *slog.Logger) (func(), error) {
	// The Kubernetes/network-facing listener serves probes only.
	rpcAddress, rpcHandler := nexusv1connect.NewAgentLocalServiceHandler(service, connect.WithReadMaxBytes(1<<20))
	rpc := http.NewServeMux()
	rpc.Handle(rpcAddress, rpcHandler)
	rpc.HandleFunc("GET "+quiescePath, service.snapshots.serve)
	rpc.HandleFunc("POST "+quiescePath+"/{id}/{phase}", service.snapshots.serve)
	rpc.HandleFunc("POST "+quiescePath+"/{id}/prepared", service.snapshots.waitCapture)
	if service.controlPlane != nil {
		rpc.HandleFunc("/nexus.v1.AgentHostingService/", http.NotFound)
		rpc.Handle("/", service.controlPlane)
	}
	probes := http.NewServeMux()
	probes.HandleFunc("GET /healthz", func(w http.ResponseWriter, _ *http.Request) {
		fmt.Fprintln(w, "ok")
	})
	probes.HandleFunc("GET /readyz", func(w http.ResponseWriter, _ *http.Request) {
		if !service.isReady() {
			http.Error(w, "Paper is not ready", http.StatusServiceUnavailable)
			return
		}
		fmt.Fprintln(w, "ready")
	})
	probes.Handle("GET /metrics", promhttp.HandlerFor(m.registry, promhttp.HandlerOpts{}))

	locals, err := net.Listen("tcp4", "127.0.0.1:9100")
	if err != nil {
		return nil, fmt.Errorf("listen for AgentLocalService: %w", err)
	}
	public, err := net.Listen("tcp", ":9101")
	if err != nil {
		locals.Close()
		return nil, fmt.Errorf("listen for probes: %w", err)
	}
	servers := [2]*http.Server{
		{Handler: rpc, ReadHeaderTimeout: 3 * time.Second, ReadTimeout: 5 * time.Second, WriteTimeout: 15 * time.Second, IdleTimeout: 30 * time.Second},
		{Handler: probes, ReadHeaderTimeout: 3 * time.Second, WriteTimeout: 5 * time.Second, IdleTimeout: 30 * time.Second},
	}
	listeners := [2]net.Listener{locals, public}
	for i, server := range servers {
		go func() {
			if err := server.Serve(listeners[i]); err != nil && !errors.Is(err, http.ErrServerClosed) {
				logger.Error("agent HTTP listener failed", "error", err)
			}
		}()
	}
	return func() {
		for _, server := range servers {
			server.Close()
		}
	}, nil
}

func podAddress(ctx context.Context, cfg Config, inCluster bool) (string, error) {
	if cfg.PodIP != "" {
		return cfg.PodIP, nil
	}
	if !inCluster {
		return "127.0.0.1", nil
	}
	name, err := os.Hostname()
	if err != nil {
		return "", err
	}
	request, cancel := context.WithTimeout(ctx, 2*time.Second)
	defer cancel()
	addresses, err := net.DefaultResolver.LookupIPAddr(request, name)
	if err != nil {
		return "", fmt.Errorf("resolve pod IP from hostname: %w", err)
	}
	for _, address := range addresses {
		if !address.IP.IsLoopback() && !address.IP.IsUnspecified() {
			return address.IP.String(), nil
		}
	}
	return "", fmt.Errorf("could not determine pod IP")
}
