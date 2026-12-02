package agent

import (
	"context"
	"errors"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"
	"time"

	"connectrpc.com/connect"
	pb "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestReportSessionRelayUsesCurrentWorkloadToken(t *testing.T) {
	tokenPath := filepath.Join(t.TempDir(), "workload-token")
	require.NoError(t, os.WriteFile(tokenPath, []byte("initial"), 0600))
	t.Setenv(workload.TokenFileVariable, tokenPath)
	received := make(chan *connect.Request[pb.SessionResultReport], 2)
	upstream := httptest.NewServer(connect.NewUnaryHandler(sessionresult.Procedure,
		func(_ context.Context, req *connect.Request[pb.SessionResultReport]) (*connect.Response[pb.ReportSessionResultResponse], error) {
			received <- req
			if req.Header().Get("Authorization") == "Bearer initial" {
				return nil, connect.NewError(connect.CodeUnavailable, errors.New("presence is synchronizing"))
			}
			return connect.NewResponse(&pb.ReportSessionResultResponse{}), nil
		}))
	defer upstream.Close()
	t.Setenv("NEXUS_CONTROLPLANE_URL", upstream.URL)
	cfg := Config{Identity: &pb.ServerIdentity{ServerId: "realm", ControlplaneUrl: upstream.URL}}
	local := newLocal(cfg, "127.0.0.1", nil)
	require.NoError(t, local.relayControlPlane(cfg, testLogger()))
	local.matchTokens.refresh = 0
	window := &pb.SessionResult{WindowStart: timestamppb.New(time.Now().Truncate(time.Minute).Add(-time.Minute))}
	request := connect.NewRequest(&pb.ReportSessionResultRequest{Result: window})
	request.Header().Set("Authorization", "Bearer paper-supplied")
	_, err := local.ReportSessionResult(t.Context(), request)
	require.Equal(t, connect.CodeUnavailable, connect.CodeOf(err))
	first := <-received
	require.Equal(t, "Bearer initial", first.Header().Get("Authorization"))
	require.Equal(t, "realm", first.Msg.ServerId)
	require.True(t, proto.Equal(window, first.Msg.Result))

	require.NoError(t, os.WriteFile(tokenPath, []byte("renewed"), 0600))
	_, err = local.ReportSessionResult(t.Context(), request)
	require.NoError(t, err)
	second := <-received
	require.Equal(t, "Bearer renewed", second.Header().Get("Authorization"))
	require.True(t, proto.Equal(first.Msg, second.Msg))
}
