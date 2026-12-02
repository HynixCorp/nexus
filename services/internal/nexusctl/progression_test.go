package nexusctl

import (
	"bytes"
	"context"
	"errors"
	"net/http/httptest"
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/stretchr/testify/require"
)

type progressionAdminFixture struct {
	nexusv1connect.UnimplementedProgressionServiceHandler
}

func (progressionAdminFixture) StartProgressionSeason(_ context.Context, req *connect.Request[v1.StartProgressionSeasonRequest]) (*connect.Response[v1.StartProgressionSeasonResponse], error) {
	return connect.NewResponse(&v1.StartProgressionSeasonResponse{Season: req.Msg.Season}), nil
}

func (progressionAdminFixture) EndProgressionSeason(_ context.Context, req *connect.Request[v1.EndProgressionSeasonRequest]) (*connect.Response[v1.EndProgressionSeasonResponse], error) {
	return connect.NewResponse(&v1.EndProgressionSeasonResponse{Season: &v1.ProgressionSeason{Id: req.Msg.SeasonId}}), nil
}

func (progressionAdminFixture) GrantProgressionXp(_ context.Context, req *connect.Request[v1.GrantProgressionXpRequest]) (*connect.Response[v1.GrantProgressionXpResponse], error) {
	return connect.NewResponse(&v1.GrantProgressionXpResponse{Level: &v1.ProgressionLevel{TotalXp: req.Msg.Xp}}), nil
}

func (progressionAdminFixture) ResetProgression(_ context.Context, _ *connect.Request[v1.ResetProgressionRequest]) (*connect.Response[v1.ResetProgressionResponse], error) {
	return connect.NewResponse(&v1.ResetProgressionResponse{}), nil
}

func (progressionAdminFixture) ReviewRankedResult(_ context.Context, req *connect.Request[v1.ReviewRankedResultRequest]) (*connect.Response[v1.ReviewRankedResultResponse], error) {
	if req.Msg.ServerId != "arena" || req.Msg.ResultId != "round-2" || req.Msg.Reason != "evidence" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("incorrect review payload"))
	}
	return connect.NewResponse(&v1.ReviewRankedResultResponse{Decision: req.Msg.Decision}), nil
}

func TestProgressionAdminCommands(t *testing.T) {
	_, handler := nexusv1connect.NewProgressionServiceHandler(progressionAdminFixture{})
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	t.Setenv("NEXUS_TOKEN", "progression-token")
	t.Setenv("NEXUS_CONTROLPLANE_URL", server.URL)
	for _, tc := range []struct {
		args []string
		want string
	}{
		{[]string{"season", "start", "-name", "Winter Season", "-ends", "2027-03-01T00:00:00Z", "winter"}, "Winter Season"},
		{[]string{"season", "end", "winter"}, "winter"},
		{[]string{"grant-xp", "-xp", "350", "-reason", "event", "-key", "a", "player"}, "350"},
		{[]string{"review-ranked", "-reason", "evidence", "arena", "round-2", "clear"}, "clear"},
		{[]string{"review-ranked", "-reason", "evidence", "arena", "round-2", "confirm"}, "confirm"},
		{[]string{"reset", "-reason", "support", "-key", "b", "player"}, "Progression reset"},
	} {
		var out, stderr bytes.Buffer
		err := Run(t.Context(), append([]string{"progression"}, tc.args...), &out, &stderr)
		require.NoError(t, err, stderr.String())
		require.Contains(t, out.String(), tc.want)
	}
}
