package social

import (
	"cmp"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"math"
	"strings"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

var errInvalidMatch = errors.New("invalid guild match result")

func (s *Service) applyMatch(ctx context.Context, event *v1.MatchResultEvent) error {
	result := event.GetResult()
	server := event.GetServerId()
	if result == nil || server == "" || len(result.ResultId) > 256 || strings.ContainsRune(result.ResultId, 0) {
		return errInvalidMatch
	}
	hasher := sha256.New()
	if result.ResultId == "" {
		payload, err := proto.MarshalOptions{Deterministic: true}.Marshal(event)
		if err != nil {
			return errInvalidMatch
		}
		_, _ = hasher.Write(payload)
	} else {
		_, _ = hasher.Write([]byte(server + "\x00" + result.ResultId))
	}
	if result.DurationSeconds < s.cfg.GuildXPMinimumSeconds {
		return nil
	}
	keyID := hex.EncodeToString(hasher.Sum(nil))
	participants := make(map[string]bool, len(result.Participants))
	for _, player := range result.Participants {
		if id, err := playerID(player.GetUuid()); err == nil {
			participants[id] = false
		}
	}
	for _, player := range result.Winners {
		if id, err := playerID(player.GetUuid()); err == nil {
			if _, wasPlaying := participants[id]; wasPlaying {
				participants[id] = true
			}
		}
	}
	if len(participants) < 2 {
		return nil
	}
	return s.store.write(ctx, func(tx transaction) error {
		fresh, err := tx.claimMatch(keyID)
		if err != nil || !fresh {
			return err
		}
		xpByGuild := map[string]int64{}
		for id, won := range participants {
			membership, exists, err := load[guildMembership](tx, key{"guild-player", id, ""})
			if err != nil {
				return err
			}
			if !exists || event.At != nil && membership.Since.After(event.At.AsTime()) {
				continue
			}
			points := s.cfg.GuildXPPerMatch
			if won {
				points += s.cfg.GuildXPPerWin
			}
			xpByGuild[membership.GuildID] += points
		}
		for id, points := range xpByGuild {
			guild, err := guildByID(tx, id)
			if err != nil {
				return err
			}
			if guild != nil {
				guild.Xp += min(points, math.MaxInt64-guild.Xp)
				guild.Level = min(guild.Xp/s.cfg.GuildXPPerLevel, math.MaxInt64-1) + 1
				if err := persistGuild(tx, guild); err != nil {
					return err
				}
			}
		}
		return nil
	})
}

func (s *Service) GetGuildLeaderboard(ctx context.Context, req *connect.Request[v1.GetGuildLeaderboardRequest]) (*connect.Response[v1.GetGuildLeaderboardResponse], error) {
	limit := cmp.Or(req.Msg.Limit, 20)
	if limit < 1 || limit > 100 {
		return nil, invalid("leaderboard limit must be between 1 and 100")
	}
	var entries []*v1.GuildLeaderboardEntry
	err := s.store.read(ctx, func(tx transaction) error {
		guilds, err := tx.topGuilds(int(limit))
		if err != nil {
			return err
		}
		for i, guild := range guilds {
			entries = append(entries, &v1.GuildLeaderboardEntry{GuildId: guild.Id, Name: guild.Name,
				Tag: guild.Tag, Xp: guild.Xp, Level: guild.Level, Rank: int32(i + 1)})
		}
		return nil
	})
	return connect.NewResponse(&v1.GetGuildLeaderboardResponse{Entries: entries}), err
}

func (s *Service) GetGuildTags(ctx context.Context, req *connect.Request[v1.GetGuildTagsRequest]) (*connect.Response[v1.GetGuildTagsResponse], error) {
	if len(req.Msg.PlayerUuids) > 200 {
		return nil, invalid("up to 200 player UUIDs are allowed")
	}
	reply := &v1.GetGuildTagsResponse{}
	err := s.store.read(ctx, func(tx transaction) error {
		seen := map[string]bool{}
		guilds := map[string]*v1.SocialGuild{}
		for _, raw := range req.Msg.PlayerUuids {
			id, err := playerID(raw)
			if err != nil {
				return err
			}
			if seen[id] {
				continue
			}
			seen[id] = true
			membership, exists, err := load[guildMembership](tx, key{"guild-player", id, ""})
			if err != nil {
				return err
			}
			if !exists {
				continue
			}
			guild, found := guilds[membership.GuildID]
			if !found {
				guild, err = guildByID(tx, membership.GuildID)
				if err != nil {
					return err
				}
				guilds[membership.GuildID] = guild
			}
			if guild != nil {
				reply.Tags = append(reply.Tags, &v1.GuildTag{PlayerUuid: id, GuildId: guild.Id, Tag: guild.Tag})
			}
		}
		return nil
	})
	return connect.NewResponse(reply), err
}
