package controlplane

import (
	"cmp"
	"context"
	"crypto/ed25519"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"net/http"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/sessionresult"
	"google.golang.org/protobuf/proto"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	sessionResultsAnnotation = "nexus.jcedeno.us/session-results"
	sessionMaxAge            = 2 * time.Minute
	sessionReceiptRetention  = 10 * time.Minute
	sessionMaxKeys           = 32
	sessionMaxKeyDelta       = 64
	sessionMaxPlayerDelta    = 256
)

type sessionPresenceBus interface {
	sessionPlayerDurations(server string, players map[string]map[string]int64, start, end time.Time) (map[string]int64, bool)
}

type sessionPublishBus interface {
	publishVerifiedSession(context.Context, ed25519.PrivateKey, string, []byte) error
}

func (b *NATSBus) publishVerifiedSession(ctx context.Context, key ed25519.PrivateKey, subject string, payload []byte) error {
	return sessionresult.Publish(ctx, b.js, key, subject, payload)
}

func (s *Service) sessionHandler(key ed25519.PublicKey) http.Handler {
	return connect.NewUnaryHandler(sessionresult.Procedure, func(ctx context.Context, req *connect.Request[v1.SessionResultReport]) (*connect.Response[v1.ReportSessionResultResponse], error) {
		token := strings.Fields(req.Header().Get("Authorization"))
		if len(token) != 2 || !strings.EqualFold(token[0], "Bearer") {
			return nil, rpcError(connect.CodeUnauthenticated, "a current server credential is required")
		}
		claims, err := platform.VerifyToken(key, token[1], s.now())
		if err != nil || claims.Role != "server" || claims.ServerUID == "" || claims.Subject != "server:"+req.Msg.GetServerId() {
			return nil, rpcError(connect.CodeUnauthenticated, "a current credential for the reporting server is required")
		}
		if err := s.admitSession(ctx, claims, req.Msg.GetResult()); err != nil {
			return nil, err
		}
		return connect.NewResponse(&v1.ReportSessionResultResponse{}), nil
	}, connect.WithReadMaxBytes(2<<20))
}

func (s *Service) admitSession(ctx context.Context, claims platform.Claims, result *v1.SessionResult) error {
	cr, current := s.currentWorkloadServer(ctx, claims)
	if !current || cr == nil {
		return rpcError(connect.CodeUnauthenticated, "reporting workload is inactive")
	}
	start := result.GetWindowStart().AsTime()
	end, now := start.Add(sessionresult.Window), s.now()
	if !result.GetWindowStart().IsValid() || !start.Equal(start.Truncate(sessionresult.Window)) ||
		end.After(now) || end.Before(now.Add(-sessionMaxAge)) {
		return invalid("session result requires a recent, completed UTC minute")
	}
	stats, err := sessionStats(result)
	if err != nil {
		return err
	}
	if cr.Spec.OwnerUUID != "" || !validLabel(cr.Spec.GameType) ||
		(cr.Spec.Kind != api.KindPersistent && cr.Spec.Kind != api.KindMinigame) {
		return rpcError(connect.CodePermissionDenied, "session results require an official workload")
	}
	var template api.ServerTemplate
	err = s.catalog.Get(ctx, client.ObjectKey{Namespace: cr.Namespace, Name: cr.Spec.TemplateRef}, &template)
	if err != nil && !kerrors.IsNotFound(err) {
		return rpcError(connect.CodeUnavailable, "the session template is unavailable")
	}
	if err != nil || !template.DeletionTimestamp.IsZero() || template.Spec.Kind != cr.Spec.Kind ||
		template.Spec.GameType != cr.Spec.GameType || template.Annotations[sessionResultsAnnotation] != "enabled" {
		return rpcError(connect.CodePermissionDenied, "the template does not allow session results")
	}

	window := sessionWindowKey(start)
	reportID := "report:" + cr.Name + ":" + window
	game := cr.Spec.GameType
	mode := cmp.Or(cr.Spec.Settings["game.mode"], template.Spec.DefaultSettings["game.mode"], "session")
	if !matchLabelPattern.MatchString(mode) {
		mode = "session"
	}
	earliest := maxTime(start, cr.CreationTimestamp.Time)
	if cr.Status.StartedTime != nil {
		earliest = maxTime(earliest, cr.Status.StartedTime.Time)
	}
	payload, err := (proto.MarshalOptions{Deterministic: true}).Marshal(result)
	if err != nil {
		return invalid("invalid session report")
	}
	digest := sha256.Sum256(payload)
	fingerprint := hex.EncodeToString(digest[:])
	err = s.store.Write(ctx, func(tx transaction) error {
		if cr.Spec.Kind != api.KindMinigame || cr.Spec.Fleet == "" {
			record, _, err := get[serverRecord](tx, servers, cr.Name)
			if err != nil {
				return err
			}
			if record.Server == nil || record.OfficialKey == "" || record.Deleting ||
				record.OfficialLost || !officialResourceMatches(record, cr) {
				return rpcError(connect.CodePermissionDenied, "session results require an official workload")
			}
		}
		previous, found, err := get[string](tx, sessionReceipts, reportID)
		if err != nil {
			return err
		}
		if found {
			if previous != fingerprint {
				return rpcError(connect.CodeAlreadyExists, "session window already has a different report")
			}
			return nil
		}
		bus, ok := s.bus.(sessionPresenceBus)
		if !ok {
			return rpcError(connect.CodeUnavailable, "session presence is unavailable")
		}
		present, ready := bus.sessionPlayerDurations(cr.Name, stats, earliest, end)
		if !ready {
			return rpcError(connect.CodeUnavailable, "proxy presence is synchronizing")
		}
		if len(present) == 0 {
			return rpcError(connect.CodeFailedPrecondition, "session players lack sufficient proxy presence on the reporting server")
		}
		event := &v1.VerifiedSessionResult{
			ServerId: cr.Name, GameType: game, Mode: mode, WindowStart: result.WindowStart,
			Players: make(map[string]*v1.SessionPlayerResult, len(present)),
		}
		for player, seconds := range present {
			creditID := "credit:" + game + ":" + player + ":" + window
			_, credited, err := tx.get(sessionReceipts, creditID)
			if err != nil {
				return err
			}
			if credited {
				continue
			}
			if err := s.applyStatDeltas(tx, game, player, stats[player]); err != nil {
				return err
			}
			if err := put(tx, sessionReceipts, creditID, window, reportID); err != nil {
				return err
			}
			profile, _, err := get[*v1.PlayerProfile](tx, players, player)
			if err != nil {
				return err
			}
			event.Players[player] = &v1.SessionPlayerResult{
				PresentSeconds: seconds, Stats: &v1.StatDeltas{Deltas: stats[player]}, PlayerName: profile.GetName(),
			}
		}
		if len(event.Players) > 0 {
			if !sessionresult.Validate(event) {
				return invalid("invalid verified session")
			}
			if err := queueEvent(tx, sessionresult.Prefix+cr.Name, event); err != nil {
				return err
			}
		}
		return put(tx, sessionReceipts, reportID, window, fingerprint)
	})
	var rejected *connect.Error
	if err != nil && !errors.As(err, &rejected) {
		s.log.WarnContext(ctx, "session admission transaction failed", "server", cr.Name, "error", err)
		return rpcError(connect.CodeUnavailable, "session result could not be recorded")
	}
	return err
}

func sessionStats(result *v1.SessionResult) (map[string]map[string]int64, error) {
	invalidStats := invalid("session result contains an invalid player or stat delta")
	if len(result.GetStats()) == 0 || len(result.GetStats()) > sessionresult.MaxPlayers {
		return nil, invalidStats
	}
	players := make(map[string]map[string]int64, len(result.Stats))
	for raw, stats := range result.Stats {
		id, err := playerID(raw)
		deltas := stats.GetDeltas()
		if err != nil || players[id] != nil || len(deltas) == 0 || len(deltas) > sessionMaxKeys {
			return nil, invalidStats
		}
		var total int64
		for key, delta := range deltas {
			if !validStatKey(key) || delta < 1 || delta > sessionMaxKeyDelta {
				return nil, invalidStats
			}
			total += delta
		}
		if total > sessionMaxPlayerDelta {
			return nil, invalidStats
		}
		players[id] = deltas
	}
	return players, nil
}

func (b *NATSBus) sessionPlayerDurations(server string, players map[string]map[string]int64, start, end time.Time) (map[string]int64, bool) {
	b.mu.Lock()
	defer b.mu.Unlock()
	if !b.playerSync.Load() || !b.conn.IsConnected() {
		return nil, false
	}
	present := make(map[string]int64, len(players))
	duration := func(interval matchPresence) time.Duration {
		return sessionPresenceDuration(interval, server, start, end)
	}
	for player := range players {
		current := b.players[player]
		longest := duration(matchPresence{current.serverID, current.since, current.expires})
		for _, interval := range b.matchHistory[player] {
			longest = max(longest, duration(interval))
		}
		if longest >= sessionresult.MinPresence {
			present[player] = int64(longest / time.Second)
		}
	}
	return present, true
}

func sessionPresenceDuration(interval matchPresence, server string, start, end time.Time) time.Duration {
	if interval.server != server {
		return 0
	}
	if interval.end.Before(end) {
		end = interval.end
	}
	return max(0, end.Sub(maxTime(start, interval.start)))
}

func sessionWindowKey(at time.Time) string { return at.UTC().Format("200601021504") }

func (s *Service) pruneSessionReceipts(ctx context.Context) error {
	before := s.now().Add(-sessionReceiptRetention)
	return s.store.Write(ctx, func(tx transaction) error { return tx.pruneSessionReceipts(before) })
}

func (tx postgresTx) pruneSessionReceipts(before time.Time) error {
	_, err := tx.tx.Exec(tx.ctx, "DELETE FROM session_receipts WHERE group_id < $1", sessionWindowKey(before))
	return err
}

func (tx memoryTx) pruneSessionReceipts(before time.Time) error {
	key := sessionWindowKey(before)
	for id, item := range tx.data[sessionReceipts] {
		if item.group < key {
			if err := tx.remove(sessionReceipts, id); err != nil {
				return err
			}
		}
	}
	return nil
}
