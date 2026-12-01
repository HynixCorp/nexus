package agent

import (
	"context"
	"encoding/json"
	"errors"
	"net/http"
	"net/http/httptest"
	"net/url"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	pb "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/gen/nexus/v1/nexusv1connect"
	"k8s.io/client-go/dynamic"
	"k8s.io/client-go/rest"
)

func TestAgentLocalService(t *testing.T) {
	for _, kind := range []pb.ServerKind{pb.ServerKind_SERVER_KIND_LOBBY, pb.ServerKind_SERVER_KIND_PERSISTENT, pb.ServerKind_SERVER_KIND_CUSTOM_GAME, pb.ServerKind_SERVER_KIND_MINIGAME} {
		t.Run(kind.String(), func(t *testing.T) {
			cfg := Config{Identity: &pb.ServerIdentity{
				ServerId: "test", Kind: kind, GameType: "uhc", TemplateId: "uhc",
				ControlplaneUrl: "http://controlplane:8080", Settings: map[string]string{"mode": "solo"},
			}, ControlToken: "scoped-token"}
			bus := &eventBus{heartbeats: make(chan struct{}, 1), matches: make(chan *pb.MatchResultEvent, 1)}
			service := newLocal(cfg, "10.0.0.15", bus)
			_, handler := nexusv1connect.NewAgentLocalServiceHandler(service)
			server := httptest.NewServer(handler)
			defer server.Close()
			client := nexusv1connect.NewAgentLocalServiceClient(server.Client(), server.URL)
			ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
			defer cancel()

			id, err := client.Identify(ctx, connect.NewRequest(&pb.IdentifyRequest{}))
			if err != nil {
				t.Fatal(err)
			}
			got := id.Msg.GetIdentity()
			if got.Kind != kind || got.Settings["mode"] != "solo" || got.ServerId != "test" {
				t.Fatalf("unexpected identity: %v", got)
			}
			if issued := kind == pb.ServerKind_SERVER_KIND_LOBBY || kind == pb.ServerKind_SERVER_KIND_PERSISTENT; (got.ControlplaneToken != "") != issued || (got.ControlplaneUrl != "") != issued {
				t.Fatal("control plane credentials did not match lobby scope")
			}
			request := connect.NewRequest(&pb.HeartbeatRequest{Heartbeat: &pb.InstanceHeartbeat{
				Tps: 19.8, Mspt: 14, MaxPlayers: 20, OpenSlots: 15, GameState: pb.GameState_GAME_STATE_WAITING,
			}})
			if _, err := client.Heartbeat(ctx, request); connect.CodeOf(err) != connect.CodeUnavailable {
				t.Fatalf("heartbeat before Paper start: %v", err)
			}
			service.active.Store(true)
			status, err := client.Heartbeat(ctx, request)
			if err != nil || status.Msg.DrainRequested || service.isReady() {
				t.Fatalf("first heartbeat = %v, %v, ready=%v", status, err, service.isReady())
			}
			service.ready.Store(true)
			event := service.event()
			if !service.isReady() || event.Address.Host != "10.0.0.15" || event.Address.Port != 25565 || event.Heartbeat.OpenSlots != 15 {
				t.Fatalf("unexpected ready event: %v", event)
			}
			service.setDrain(true)
			status, err = client.Heartbeat(ctx, request)
			if err != nil || !status.Msg.DrainRequested || service.isReady() || service.event().Heartbeat.OpenSlots != 0 {
				t.Fatalf("drained heartbeat = %v, %v, ready=%v", status, err, service.isReady())
			}

			match := connect.NewRequest(&pb.ReportMatchResultRequest{Result: &pb.MatchResult{Mode: "solo"}})
			if _, err := client.ReportMatchResult(ctx, match); err != nil {
				t.Fatal(err)
			}
			if _, err := client.ReportMatchResult(ctx, match); connect.CodeOf(err) != connect.CodeResourceExhausted {
				t.Fatalf("full result queue: %v", err)
			}
			select {
			case event := <-bus.matches:
				if event.GetServerId() != "test" || event.GetResult().GetMode() != "solo" || !event.GetAt().IsValid() {
					t.Fatalf("unexpected match event: %v", event)
				}
			default:
				t.Fatal("match was not enqueued")
			}

			for _, delay := range []int32{7, 1} {
				if _, err := client.RequestShutdown(ctx, connect.NewRequest(&pb.RequestShutdownRequest{DelaySeconds: delay})); err != nil {
					t.Fatal(err)
				}
			}
			select {
			case got := <-service.requests:
				if got.delay != 7*time.Second {
					t.Fatalf("shutdown was rescheduled: %+v", got)
				}
			default:
				t.Fatal("shutdown was not scheduled")
			}
			if len(service.requests) != 0 {
				t.Fatal("shutdown was scheduled twice")
			}
		})
	}
}

func TestServerWatchAndPatchStayScoped(t *testing.T) {
	const resourcePath = "/apis/nexus.jcedeno.us/v1alpha1/namespaces/nexus/minecraftservers"
	const initial = `{"apiVersion":"nexus.jcedeno.us/v1alpha1","kind":"MinecraftServer","metadata":{"name":"test","resourceVersion":"17"}}`
	const draining = `{"type":"MODIFIED","object":{"apiVersion":"nexus.jcedeno.us/v1alpha1","kind":"MinecraftServer","metadata":{"name":"test","resourceVersion":"18","annotations":{"nexus.jcedeno.us/drain-requested":"true"}}}}`
	var patched atomic.Bool
	server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "application/json")
		switch {
		case r.Method == "GET" && r.URL.Path == resourcePath+"/test":
			w.Write([]byte(initial))
		case r.Method == "GET" && r.URL.Path == resourcePath:
			if params := r.URL.Query(); !sameWatchParams(params) {
				t.Errorf("unexpected watch query: %v", params)
			}
			w.Write([]byte(draining + "\n"))
		case r.Method == "PATCH" && r.URL.Path == resourcePath+"/test":
			var payload map[string]json.RawMessage
			if err := json.NewDecoder(r.Body).Decode(&payload); err != nil || len(payload) != 1 ||
				string(payload["metadata"]) != `{"annotations":{"nexus.jcedeno.us/players":"3"}}` {
				t.Errorf("unexpected patch: %v, %v", payload, err)
			}
			patched.Store(true)
			w.Write([]byte(initial))
		default:
			t.Errorf("unexpected API request %s %s", r.Method, r.URL)
			http.NotFound(w, r)
		}
	}))
	defer server.Close()
	client, err := dynamic.NewForConfig(&rest.Config{Host: server.URL})
	if err != nil {
		t.Fatal(err)
	}
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	resource := serverResource{client.Resource(api.GroupVersion.WithResource("minecraftservers")).Namespace("nexus"), "test"}
	var drains []bool
	if err := resource.watchOnce(ctx, func(a map[string]string) { drains = append(drains, a[api.AnnotationDrainRequested] == "true") }); err != nil && !errors.Is(err, context.Canceled) {
		t.Fatal(err)
	}
	if len(drains) != 2 || drains[0] || !drains[1] {
		t.Fatalf("unexpected drain sequence %v", drains)
	}
	if err := resource.patch(ctx, map[string]string{api.AnnotationPlayers: "3"}); err != nil || !patched.Load() {
		t.Fatalf("expected namespaced annotation patch: %v", err)
	}
}

func sameWatchParams(params url.Values) bool {
	return params.Get("fieldSelector") == "metadata.name=test" &&
		params.Get("resourceVersion") == "17" && params.Get("watch") == "true"
}
