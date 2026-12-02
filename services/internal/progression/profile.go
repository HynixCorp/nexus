package progression

import (
	"context"
	"maps"
	"slices"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func (s *Service) GetProgressionProfile(ctx context.Context, req *connect.Request[v1.GetProgressionProfileRequest]) (*connect.Response[v1.GetProgressionProfileResponse], error) {
	id, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	viewer, err := optionalActor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	var profile *v1.ProgressionProfile
	err = s.store.read(ctx, func(tx transaction) error {
		p, found, err := load[player](tx, "player", id, "")
		if err != nil {
			return err
		}
		if (!found || p.Private) && viewer != id {
			return missing("progression profile not found")
		}
		profile, err = s.profile(tx, id, p, s.now())
		return err
	})
	return respond(&v1.GetProgressionProfileResponse{Profile: profile}, err)
}

func (s *Service) profile(tx transaction, id string, p player, at time.Time) (*v1.ProgressionProfile, error) {
	active, err := seasonAt(tx, at)
	if err != nil {
		return nil, err
	}
	profile := &v1.ProgressionProfile{Player: &v1.PlayerRef{Uuid: id, Name: p.Name}, Private: p.Private,
		Level: s.config.levelFor(p.XP), SeasonId: active.ID}
	profile.Achievements, err = s.achievements(tx, id, at, false)
	if err != nil {
		return nil, err
	}
	groups, err := loadAll[statGroup](tx, "stats", id)
	if err != nil {
		return nil, err
	}
	games := make(map[string]*v1.ProgressionGameStats)
	for _, group := range groups {
		stats := games[group.Game]
		if stats == nil {
			stats = &v1.ProgressionGameStats{GameType: group.Game, Lifetime: make(map[string]int64)}
			games[group.Game] = stats
		}
		s.mergeProfileStats(stats.Lifetime, group)
	}
	if active.ID != "" {
		seasonStats, err := loadAll[statGroup](tx, "stats:"+active.ID, id)
		if err != nil {
			return nil, err
		}
		for _, group := range seasonStats {
			if stats := games[group.Game]; stats != nil {
				stats.Season = make(map[string]int64, len(group.Values))
				s.mergeProfileStats(stats.Season, group)
			}
		}
		ranks, err := loadAll[rank](tx, "rank:"+active.ID, id)
		if err != nil {
			return nil, err
		}
		for _, ranked := range ranks {
			profile.Ranks = append(profile.Ranks, s.config.Ranked.proto(ranked, at))
		}
	}
	if err := profileWinstreaks(tx, id, active.ID, games); err != nil {
		return nil, err
	}
	for _, game := range slices.Sorted(maps.Keys(games)) {
		profile.Games = append(profile.Games, games[game])
	}
	return profile, nil
}

func (s *Service) SetProgressionPrivacy(ctx context.Context, req *connect.Request[v1.SetProgressionPrivacyRequest]) (*connect.Response[v1.SetProgressionPrivacyResponse], error) {
	id, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	err = s.store.write(ctx, func(tx transaction) error {
		p, _, err := load[player](tx, "player", id, "")
		if err != nil || p.Private == req.Msg.Private {
			return err
		}
		p.Private = req.Msg.Private
		if err := save(tx, "player", id, "", p); err != nil {
			return err
		}
		return tx.changeVisibility()
	})
	return respond(&v1.SetProgressionPrivacyResponse{}, err)
}
