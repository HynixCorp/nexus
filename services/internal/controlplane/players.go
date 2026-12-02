package controlplane

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"math"
	"slices"
	"strings"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// GetProfile returns durable player information and current plan usage.
func (s *Service) GetProfile(ctx context.Context, req *connect.Request[v1.GetProfileRequest]) (*connect.Response[v1.GetProfileResponse], error) {
	id, err := playerID(req.Msg.Uuid)
	if err != nil {
		return nil, err
	}
	var profile *v1.PlayerProfile
	err = s.store.Read(ctx, func(tx transaction) error {
		current, _, err := get[*v1.PlayerProfile](tx, players, id)
		if err != nil {
			return err
		}
		profile, err = profileWithQuota(tx, id, current)
		return err
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.GetProfileResponse{Profile: profile}), nil
}

// TouchProfile records a proxy login while preserving the player's plan and roles.
func (s *Service) TouchProfile(ctx context.Context, req *connect.Request[v1.TouchProfileRequest]) (*connect.Response[v1.TouchProfileResponse], error) {
	claims := identity(ctx)
	if claims.Role == "proxy" {
		proxyID := req.Msg.ProxyId
		if proxyID == "" || proxyID == "*" || len(proxyID) > 253 || strings.ContainsAny(proxyID, " \r\n\t:") {
			return nil, invalid("a valid proxy_id is required")
		}
		if claims.Subject != "proxy:*" && claims.Subject != "proxy:"+proxyID {
			return nil, rpcError(connect.CodePermissionDenied, "proxy token does not match proxy_id")
		}
	}
	player, err := playerReference(req.Msg.Player)
	if err != nil {
		return nil, err
	}
	locale := strings.TrimSpace(req.Msg.Locale)
	if len(locale) > 32 || strings.ContainsRune(locale, 0) {
		return nil, invalid("invalid player locale")
	}
	var profile *v1.PlayerProfile
	err = s.store.Write(ctx, func(tx transaction) error {
		current, found, err := get[*v1.PlayerProfile](tx, players, player.Uuid)
		if err != nil {
			return err
		}
		now := timestamppb.New(s.now())
		if !found {
			current = &v1.PlayerProfile{Uuid: player.Uuid, Plan: "free", Locale: "en_US"}
		}
		if current.FirstSeen == nil {
			// Also covers a profile created ahead of the first login, by a role or plan grant.
			current.FirstSeen = now
		}
		current.Name = cmp.Or(player.Name, current.Name)
		current.Locale = cmp.Or(locale, current.Locale)
		current.LastSeen = now
		if err := put(tx, players, player.Uuid, current.Plan, current); err != nil {
			return err
		}
		profile, err = profileWithQuota(tx, player.Uuid, current)
		return err
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.TouchProfileResponse{Profile: profile}), nil
}

func playerReference(raw *v1.PlayerRef) (*v1.PlayerRef, error) {
	id, err := playerID(raw.GetUuid())
	if err != nil {
		return nil, err
	}
	name := strings.TrimSpace(raw.GetName())
	if len(name) > 64 || strings.ContainsRune(name, 0) {
		return nil, invalid("invalid player name")
	}
	return &v1.PlayerRef{Uuid: id, Name: name}, nil
}

func profileWithQuota(tx transaction, id string, profile *v1.PlayerProfile) (*v1.PlayerProfile, error) {
	if profile == nil {
		profile = &v1.PlayerProfile{Uuid: id, Plan: "free", Locale: "en_US"}
	}
	plan, err := namedPlan(tx, profile.Plan)
	if err != nil {
		return nil, err
	}
	profile.MaxOwnedServers = plan.MaxOwned
	profile.OwnedServers, err = ownedCount(tx, id)
	return profile, err
}

func statID(game, player string) string { return game + ":" + player }

// UseMinimumStats excludes progression measurements from legacy additive statistics.
// Configure it before serving requests or starting match consumers.
func (s *Service) UseMinimumStats(isMinimum func(game, stat string) bool) {
	s.minimumStat = isMinimum
}

func (s *Service) isMinimumStat(game, stat string) bool {
	return s.minimumStat != nil && s.minimumStat(game, stat)
}

func validStatKey(key string) bool {
	if key == "" || len(key) > 64 {
		return false
	}
	for _, ch := range key {
		if !(ch >= 'a' && ch <= 'z' || ch >= 'A' && ch <= 'Z' ||
			ch >= '0' && ch <= '9' || ch == '_' || ch == '.' || ch == '-') {
			return false
		}
	}
	return true
}

// GetStats returns a player's accumulated stat deltas for one game.
func (s *Service) GetStats(ctx context.Context, req *connect.Request[v1.GetStatsRequest]) (*connect.Response[v1.GetStatsResponse], error) {
	id, err := playerID(req.Msg.Uuid)
	if err != nil {
		return nil, err
	}
	game := req.Msg.GameType
	if !validLabel(game) {
		return nil, invalid("invalid game_type")
	}
	response := &v1.PlayerStats{Uuid: id, GameType: game}
	err = s.store.Read(ctx, func(tx transaction) error {
		stats, _, err := get[map[string]int64](tx, playerStats, statID(game, id))
		if err != nil {
			return err
		}
		for key, value := range stats {
			if s.isMinimumStat(game, key) {
				continue
			}
			response.Stats = append(response.Stats, &v1.StatEntry{Key: key, Value: value})
		}
		slices.SortFunc(response.Stats, func(a, b *v1.StatEntry) int { return cmp.Compare(a.Key, b.Key) })
		return nil
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.GetStatsResponse{Stats: response}), nil
}

// Leaderboard ranks players by a game stat with stable UUID tie-breaking.
func (s *Service) Leaderboard(ctx context.Context, req *connect.Request[v1.LeaderboardRequest]) (*connect.Response[v1.LeaderboardResponse], error) {
	game, key := req.Msg.GameType, req.Msg.StatKey
	if !validLabel(game) || !validStatKey(key) {
		return nil, invalid("valid game_type and stat_key are required")
	}
	limit := cmp.Or(req.Msg.Limit, 10)
	if limit < 1 || limit > 100 {
		return nil, invalid("limit must be between 1 and 100")
	}
	response := &v1.LeaderboardResponse{}
	if s.isMinimumStat(game, key) {
		return connect.NewResponse(response), nil
	}
	err := s.store.Read(ctx, func(tx transaction) error {
		stats, err := tx.leaders(game, key, int(limit))
		if err != nil {
			return err
		}
		for index, score := range stats {
			profile, _, err := get[*v1.PlayerProfile](tx, players, score.player)
			if err != nil {
				return err
			}
			response.Entries = append(response.Entries, &v1.LeaderboardEntry{
				Player: &v1.PlayerRef{Uuid: score.player, Name: profile.GetName()}, Value: score.value, Rank: int32(index + 1),
			})
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

var errInvalidMatch = errors.New("invalid match result")

func (s *Service) ingestVerifiedMatch(ctx context.Context, event *v1.MatchResultEvent) error {
	if !validLabel(event.GetServerId()) || event.GetAt() == nil || !event.At.IsValid() ||
		!validLabel(event.GetResult().GetGameType()) {
		return errInvalidMatch
	}
	result := event.Result
	if len(result.Stats) > 512 || len(result.Participants) > 512 || len(result.Winners) > 512 {
		return errInvalidMatch
	}
	normalized := make(map[string]map[string]int64, len(result.Stats))
	for raw, stats := range result.Stats {
		id, err := playerID(raw)
		if err != nil || len(stats.GetDeltas()) > 128 || normalized[id] != nil {
			return errInvalidMatch
		}
		deltas := stats.GetDeltas()
		for key := range deltas {
			if !validStatKey(key) {
				return errInvalidMatch
			}
		}
		if len(deltas) > 0 {
			normalized[id] = deltas
		}
	}
	dedupeKey, err := matchResultKey(event)
	if err != nil {
		return err
	}
	return s.store.Write(ctx, func(tx transaction) error {
		_, found, err := tx.get(matchResults, dedupeKey)
		if err != nil || found {
			return err
		}
		game := result.GameType
		for player, deltas := range normalized {
			if err := s.applyStatDeltas(tx, game, player, deltas); err != nil {
				return err
			}
		}
		participants, err := matchRoster(result)
		if err != nil {
			return errInvalidMatch
		}
		for player := range participants {
			id := statID(verifiedParticipation, player)
			count, _, err := get[int64](tx, playerStats, id)
			if err != nil {
				return err
			}
			if err := put(tx, playerStats, id, verifiedParticipation, addStat(count, 1)); err != nil {
				return err
			}
		}
		return put(tx, matchResults, dedupeKey, game, event)
	})
}

func (s *Service) applyStatDeltas(tx transaction, game, player string, deltas map[string]int64) error {
	id := statID(game, player)
	current, exists, err := get[map[string]int64](tx, playerStats, id)
	if err != nil {
		return err
	}
	if !exists {
		current = make(map[string]int64)
	}
	for key, delta := range deltas {
		if s.isMinimumStat(game, key) {
			continue
		}
		current[key] = addStat(current[key], delta)
	}
	return put(tx, playerStats, id, game, current)
}

// An internal namespace that public GetStats rejects as a game type.
const verifiedParticipation = "_verified_participation"

// VerifiedGamesPlayed counts unique admitted matches containing this player.
func (s *Service) VerifiedGamesPlayed(ctx context.Context, player string) (count int64, err error) {
	id, err := playerID(player)
	if err != nil {
		return 0, err
	}
	err = s.store.Read(ctx, func(tx transaction) error {
		var err error
		count, _, err = get[int64](tx, playerStats, statID(verifiedParticipation, id))
		return err
	})
	return count, err
}

func matchResultKey(event *v1.MatchResultEvent) (string, error) {
	if id := event.Result.ResultId; id != "" {
		if len(id) > 256 || strings.ContainsRune(id, 0) {
			return "", errInvalidMatch
		}
		return "id:" + event.ServerId + ":" + id, nil
	}
	payload, err := (proto.MarshalOptions{Deterministic: true}).Marshal(event)
	if err != nil {
		return "", fmt.Errorf("%w: %v", errInvalidMatch, err)
	}
	hash := sha256.Sum256(payload)
	return hex.EncodeToString(hash[:]), nil
}

func addStat(value, delta int64) int64 {
	switch {
	case delta > 0 && value > math.MaxInt64-delta:
		return math.MaxInt64
	case delta < 0 && value < math.MinInt64-delta:
		return math.MinInt64
	default:
		return value + delta
	}
}
