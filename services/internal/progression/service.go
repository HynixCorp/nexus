package progression

import (
	"context"
	"fmt"
	"sync"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// Economy is the narrow reward and entitlement boundary used by progression.
// Implementations must deduplicate grants by player and key, even after failure.
type Economy interface {
	GrantProgressionReward(ctx context.Context, player, key, reason string, reward Reward) error
	HasPremiumPass(ctx context.Context, player, season string) (bool, error)
}

// Service owns progression ingestion, leaderboard queries and personal rewards.
type Service struct {
	passPreviewReads webauth.PublicReadLimiter
	passSessionReads webauth.PublicReadLimiter
	profileReads     webauth.PublicReadLimiter
	leaderboardReads webauth.PublicReadLimiter
	store            Store
	config           Config
	economy          Economy
	seasonalXP       func(context.Context, string, string, time.Time) (int64, error)
	now              func() time.Time
	cache            leaderboardCache
}

type leaderboardCache struct {
	mu      sync.Mutex
	entries map[board]cachedBoard
}

type cachedBoard struct {
	scores   []score
	revision int64
	streaks  int64
	expires  time.Time
}

// New creates a service and initializes season-1 on a fresh store.
func New(ctx context.Context, store Store, cfg Config, economy Economy) (*Service, error) {
	if err := cfg.validate(); err != nil {
		return nil, err
	}
	s := &Service{store: store, config: cfg, economy: economy, now: time.Now,
		cache: leaderboardCache{entries: make(map[board]cachedBoard)}}
	err := store.write(ctx, func(tx transaction) error {
		_, exists, err := load[season](tx, "season", "", "season-1")
		if err != nil || exists {
			return err
		}
		start := s.now().UTC().Truncate(24 * time.Hour)
		first := season{ID: "season-1", Name: "Season 1", Start: start,
			End: start.AddDate(0, 0, cfg.InitialSeasonDays), Tiers: cfg.Pass}
		return save(tx, "season", "", first.ID, first)
	})
	return s, err
}

func rpcError(code connect.Code, message string) error {
	return connect.NewError(code, fmt.Errorf("%s", message))
}

func invalid(message string) error      { return rpcError(connect.CodeInvalidArgument, message) }
func missing(message string) error      { return rpcError(connect.CodeNotFound, message) }
func precondition(message string) error { return rpcError(connect.CodeFailedPrecondition, message) }

func playerID(raw string) (string, error) {
	id, err := uuid.Parse(raw)
	if err != nil || id == uuid.Nil {
		return "", invalid("a valid Minecraft player UUID is required")
	}
	return id.String(), nil
}

func seasonAt(tx transaction, at time.Time) (season, error) {
	seasons, err := loadAll[season](tx, "season", "")
	if err != nil {
		return season{}, err
	}
	for _, s := range seasons {
		if s.contains(at) {
			return s, nil
		}
	}
	return season{}, nil
}

func findSeason(tx transaction, id string, at time.Time) (season, error) {
	if id == "" {
		return seasonAt(tx, at)
	}
	s, _, err := load[season](tx, "season", "", id)
	return s, err
}

func (s season) proto() *v1.ProgressionSeason {
	if s.ID == "" {
		return nil
	}
	return &v1.ProgressionSeason{Id: s.ID, DisplayName: s.Name,
		StartsAt: timestamppb.New(s.Start), EndsAt: timestamppb.New(s.End)}
}
