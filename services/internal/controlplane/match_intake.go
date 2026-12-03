package controlplane

import (
	"context"
	"crypto/ed25519"
	"net/http"
	"regexp"
	"slices"
	"strings"
	"time"
	"unicode/utf8"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const matchRewardsAnnotation = "nexus.jcedeno.us/match-rewards"

var (
	resultIDPattern   = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9:_./-]{0,159}$`)
	matchLabelPattern = regexp.MustCompile(`^[a-z0-9][a-z0-9_.-]{0,63}$`)
)

type matchIntakeBus interface {
	publishVerifiedMatch(context.Context, ed25519.PrivateKey, *v1.MatchResultEvent) error
	matchParticipantsPresent(server string, players map[string]bool, start, end time.Time) (present, ready bool)
}

// matchHandler admits results independently of the shared workload broker login.
func (s *Service) matchHandler(key ed25519.PublicKey) http.Handler {
	return connect.NewUnaryHandler(matchresult.Procedure, func(ctx context.Context, req *connect.Request[v1.MatchResultEvent]) (*connect.Response[v1.ReportMatchResultResponse], error) {
		token := strings.Fields(req.Header().Get("Authorization"))
		if len(token) != 2 || !strings.EqualFold(token[0], "Bearer") {
			return nil, rpcError(connect.CodeUnauthenticated, "a current server credential is required")
		}
		claims, err := platform.VerifyToken(key, token[1], s.now())
		if err != nil || claims.Role != "server" || claims.ServerUID == "" || claims.Subject != "server:"+req.Msg.GetServerId() {
			return nil, rpcError(connect.CodeUnauthenticated, "a current credential for the reporting server is required")
		}
		if err := s.admitMatch(ctx, claims, req.Msg); err != nil {
			return nil, err
		}
		return connect.NewResponse(&v1.ReportMatchResultResponse{}), nil
	}, connect.WithReadMaxBytes(1<<20))
}

func (s *Service) admitMatch(ctx context.Context, claims platform.Claims, event *v1.MatchResultEvent) error {
	cr, current := s.currentWorkloadServer(ctx, claims)
	if cr == nil || !current {
		return rpcError(connect.CodeUnauthenticated, "reporting workload is inactive")
	}
	result := event.GetResult()
	now, end := s.now(), event.GetAt().AsTime()
	if result == nil || !resultIDPattern.MatchString(result.ResultId) || !event.GetAt().IsValid() ||
		end.After(now.Add(5*time.Second)) || end.Before(now.Add(-matchresult.MaxAge)) ||
		result.DurationSeconds < 0 || result.DurationSeconds > int64(matchresult.MaxDuration/time.Second) {
		return rpcError(connect.CodeInvalidArgument, "invalid match ID, duration or completion time")
	}
	// A successful empty response acknowledges an ineligible match and lets
	// Paper release its outbox for short rounds and unrated workloads.
	tournament := cr.Spec.Settings[tournamentArenaSetting] == cr.Name && strings.HasPrefix(cr.Name, "cup-") && cr.Spec.Kind == api.KindMinigame
	if (!tournament && result.DurationSeconds < int64(matchresult.MinDuration/time.Second)) ||
		len(result.Participants) < matchresult.MinParticipants {
		return nil
	}
	var template api.ServerTemplate
	err := s.catalog.Get(ctx, client.ObjectKey{Namespace: s.config.Namespace, Name: cr.Spec.TemplateRef}, &template)
	if kerrors.IsNotFound(err) || cr.Spec.TemplateRef == "" {
		return nil
	}
	if err != nil {
		return rpcError(connect.CodeUnavailable, "match template is unavailable")
	}
	if !matchAllowed(cr, &template, result) {
		return nil
	}
	roster, err := matchRoster(result)
	if err != nil {
		return err
	}
	if len(roster) < matchresult.MinParticipants {
		return nil
	}
	if tournament && !matchesTournamentRoster(cr.Spec.Settings, roster) {
		return rpcError(connect.CodeFailedPrecondition, "match participants differ from the tournament roster")
	}
	bus, ok := s.bus.(matchIntakeBus)
	if !ok || s.credentials == nil || len(s.credentials.key) != ed25519.PrivateKeySize {
		return rpcError(connect.CodeUnavailable, "verified match intake is unavailable")
	}
	start := end.Add(-time.Duration(result.DurationSeconds) * time.Second)
	present, ready := bus.matchParticipantsPresent(cr.Name, roster, maxTime(start, cr.CreationTimestamp.Time), end)
	if !ready {
		return rpcError(connect.CodeUnavailable, "proxy presence is synchronizing")
	}
	if !present {
		return rpcError(connect.CodeFailedPrecondition, "match participants lack proxy presence on the reporting server")
	}
	if tournament {
		if s.admitArenaResult == nil {
			return rpcError(connect.CodeUnavailable, "tournament result intake is unavailable")
		}
		if err := s.admitArenaResult(ctx, event); err != nil {
			s.log.WarnContext(ctx, "tournament result commit failed", "server", cr.Name, "error", err)
			return rpcError(connect.CodeUnavailable, "tournament result could not be committed")
		}
		return nil
	}
	if err := bus.publishVerifiedMatch(ctx, s.credentials.key, event); err != nil {
		s.log.WarnContext(ctx, "verified match publish failed", "server", cr.Name, "error", err)
		return rpcError(connect.CodeUnavailable, "match result could not be confirmed by JetStream")
	}
	return nil
}

func maxTime(a, b time.Time) time.Time {
	if a.After(b) {
		return a
	}
	return b
}

func matchAllowed(cr *api.MinecraftServer, template *api.ServerTemplate, result *v1.MatchResult) bool {
	if !template.DeletionTimestamp.IsZero() || !matchLabelPattern.MatchString(result.GameType) ||
		result.GameType != cr.Spec.GameType || result.GameType != template.Spec.GameType ||
		!matchLabelPattern.MatchString(result.Mode) {
		return false
	}
	policy := template.Annotations[matchRewardsAnnotation]
	switch cr.Spec.Kind {
	case api.KindMinigame:
		if template.Spec.Kind != api.KindMinigame || (policy != "" && policy != "enabled") {
			return false
		}
	case api.KindCustomGame, api.KindPersistent:
		if policy != "enabled" || strings.Contains(result.Mode, "ranked") {
			return false
		}
	default:
		return false
	}
	mode := cr.Spec.Settings["game.mode"]
	if mode == "" {
		mode = template.Spec.DefaultSettings["game.mode"]
	}
	for _, opt := range template.Spec.Options {
		if opt.Key != "game.mode" {
			continue
		}
		if mode == "" {
			mode = opt.DefaultValue
		}
		// Arcade's Mixed rotation emits the chosen round mode.
		if result.GameType == "arcade" && mode == "mixed" && slices.Contains(opt.Choices, result.Mode) {
			return true
		}
	}
	return mode == result.Mode
}

func matchRoster(result *v1.MatchResult) (map[string]bool, error) {
	invalid := rpcError(connect.CodeInvalidArgument, "match contains an invalid roster or stat delta")
	if len(result.Participants) > 512 || len(result.Winners) > 512 || len(result.Stats) > 512 {
		return nil, invalid
	}
	players := make(map[string]bool, len(result.Participants))
	for _, ref := range result.Participants {
		id, err := playerID(ref.GetUuid())
		if err != nil || len(ref.GetName()) > 64 || !utf8.ValidString(ref.GetName()) || strings.ContainsRune(ref.GetName(), 0) {
			return nil, invalid
		}
		players[id] = true
	}
	if flagged := result.ReviewParticipantUuid; flagged != "" && (!players[flagged] || !strings.Contains(result.Mode, "ranked")) {
		return nil, invalid
	}
	for _, ref := range result.Winners {
		id, err := playerID(ref.GetUuid())
		if err != nil || !players[id] {
			return nil, invalid
		}
	}
	statPlayers := make(map[string]bool, len(result.Stats))
	for raw, stats := range result.Stats {
		id, err := playerID(raw)
		if err != nil || !players[id] || statPlayers[id] || len(stats.GetDeltas()) > 128 {
			return nil, invalid
		}
		statPlayers[id] = true
		for stat, delta := range stats.GetDeltas() {
			if !validStatKey(stat) || !validMatchDelta(stat, delta, result.DurationSeconds) {
				return nil, invalid
			}
		}
	}
	return players, nil
}

// validMatchDelta bounds a single player's contribution before any consumer
// sees it. The general ceiling accommodates millisecond measurements across
// the longest supported round. Custom signed counters may include corrections.
func validMatchDelta(stat string, delta, seconds int64) bool {
	switch stat {
	case "wins", "losses", "games_played", "matches_played":
		return delta == 0 || delta == 1
	case "seconds_played":
		return delta >= 0 && delta <= seconds
	default:
		limit := matchresult.MaxDuration.Milliseconds()
		return delta >= -limit && delta <= limit
	}
}
