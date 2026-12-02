package growth

import (
	"context"
	"fmt"
	"maps"
	"slices"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const (
	voteSubject     = "nexus.growth.vote"
	partySubject    = "nexus.growth.party"
	reminderSubject = "nexus.growth.reminder"
)

type voting struct {
	Last     map[string]time.Time
	Day      string
	Streak   int32
	Reminder string
}

type voteParty struct {
	Number, Count int64
	Voters        map[string]bool
}

func voteNext(v voting, site VoteSite) time.Time {
	return v.Last[site.ID].Add(time.Duration(site.CooldownMinutes) * time.Minute)
}

func (s *Service) acceptVote(ctx context.Context, vote receivedVote) error {
	if s.deps.Granter == nil {
		return errDisabled
	}
	now := s.now()
	if !s.validVoteTime(now, vote.cast) {
		return errInvalid
	}
	player := vote.player
	if player == "" && s.deps.ResolveName != nil {
		var err error
		player, err = s.deps.ResolveName(ctx, vote.username)
		if err != nil {
			return err
		}
	}
	if player = playerID(player); player == "" {
		return errIneligible
	}
	// Normalize seconds and milliseconds to the same replay identity and
	// ignore the client-provided address and per-connection challenge.
	id := "vote:" + hash(fmt.Sprintf("%s:%s:%d", vote.site.ID, player, vote.cast.Unix()))
	return s.db.update(ctx, "voting", func(tx transaction) error {
		now := s.now()
		if !s.validVoteTime(now, vote.cast) {
			return errInvalid
		}
		if seen, err := read[bool](tx, id); err != nil || seen {
			return err
		}
		key := "votes:" + player
		state, err := read[voting](tx, key)
		if err != nil {
			return err
		}
		if now.Before(voteNext(state, vote.site)) {
			return nil
		}
		if state.Last == nil {
			state.Last = make(map[string]time.Time)
		}
		state.Last[vote.site.ID] = now
		if today := date(now); state.Day < today {
			state.Streak = nextDaily(dailyClaim{Day: state.Day, Streak: state.Streak}, day(now), false).Streak
			state.Day = today
		}
		if err := tx.put(key, state); err != nil {
			return err
		}
		if err := tx.put(id, true); err != nil {
			return err
		}
		if err := tx.record(event{ID: id, Kind: "vote", Player: player, At: now}); err != nil {
			return err
		}
		if err := s.grant(tx, "vote", id, player, vote.site.RewardCoins, now); err != nil {
			return err
		}
		if err := queueVoteEvent(tx, voteSubject, &v1.GrowthVoteEvent{Id: id, PlayerUuid: player, SiteId: vote.site.ID,
			At: timestamppb.New(now)}, now); err != nil {
			return err
		}
		return s.addPartyVote(tx, player, now)
	})
}

func (s *Service) validVoteTime(now, cast time.Time) bool {
	return now.Sub(cast) <= time.Duration(s.config.VoteMaxAgeMinutes)*time.Minute && !cast.After(now.Add(2*time.Minute))
}

func queueVoteEvent(tx transaction, subject string, event *v1.GrowthVoteEvent, now time.Time) error {
	data, err := proto.Marshal(event)
	if err != nil {
		return err
	}
	return enqueue(tx, "nats", subject+":"+event.Id, event.PlayerUuid, published{subject, data}, now)
}

func (s *Service) addPartyVote(tx transaction, player string, now time.Time) error {
	if s.config.VotePartyThreshold == 0 {
		return nil
	}
	const key = "vote-party"
	party, err := read[voteParty](tx, key)
	if err != nil {
		return err
	}
	if party.Voters == nil {
		party.Voters = make(map[string]bool)
	}
	party.Count++
	party.Voters[player] = true
	if party.Count >= s.config.VotePartyThreshold {
		party.Number++
		id := fmt.Sprintf("party:%d", party.Number)
		for _, voter := range slices.Sorted(maps.Keys(party.Voters)) {
			if err := s.grant(tx, "party", id+":"+voter, voter, s.config.VotePartyCoins, now); err != nil {
				return err
			}
		}
		if err := queueVoteEvent(tx, partySubject, &v1.GrowthVoteEvent{Id: id, PartyNumber: party.Number,
			At: timestamppb.New(now)}, now); err != nil {
			return err
		}
		if s.config.VotePartyMessage != "" {
			data, err := proto.Marshal(&v1.BroadcastEvent{Minimessage: s.config.VotePartyMessage})
			if err != nil {
				return err
			}
			if err := enqueue(tx, "nats", "broadcast:"+id, "", published{"nexus.broadcast", data}, now); err != nil {
				return err
			}
		}
		party.Count, party.Voters = 0, nil
	}
	return tx.put(key, party)
}

// GetVoteStatus returns active vote URLs, per-site cooldowns and party progress.
func (s *Service) GetVoteStatus(ctx context.Context, _ *connect.Request[v1.GetVoteStatusRequest]) (*connect.Response[v1.GetVoteStatusResponse], error) {
	player, now := actor(ctx), s.now()
	response := &v1.GetVoteStatusResponse{PartyThreshold: s.config.VotePartyThreshold}
	err := s.db.update(ctx, "", func(tx transaction) error {
		state, err := read[voting](tx, "votes:"+player)
		if err != nil {
			return err
		}
		if state.Day >= date(day(now).AddDate(0, 0, -1)) {
			response.Streak = state.Streak
		}
		party, err := read[voteParty](tx, "vote-party")
		if err != nil {
			return err
		}
		response.PartyVotes = party.Count
		for _, site := range s.config.VoteSites {
			entry := &v1.GrowthVoteSite{Id: site.ID, DisplayName: site.DisplayName, Url: site.URL, RewardCoins: site.RewardCoins}
			if next := voteNext(state, site); next.After(now) {
				entry.NextVoteAt = timestamppb.New(next)
			}
			response.Sites = append(response.Sites, entry)
		}
		return nil
	})
	return connect.NewResponse(response), s.rpcError(ctx, err)
}

func (s *Service) remind(ctx context.Context, player string, now time.Time) error {
	if s.config.VoteReminder == "" || len(s.config.VoteSites) == 0 {
		return nil
	}
	return s.db.update(ctx, "voting", func(tx transaction) error {
		key := "votes:" + player
		state, err := read[voting](tx, key)
		if err != nil || state.Reminder == date(now) {
			return err
		}
		site := slices.IndexFunc(s.config.VoteSites, func(site VoteSite) bool { return !voteNext(state, site).After(now) })
		if site == -1 {
			return nil
		}
		state.Reminder = date(now)
		if err := tx.put(key, state); err != nil {
			return err
		}
		return queueVoteEvent(tx, reminderSubject, &v1.GrowthVoteEvent{Id: "reminder:" + player + ":" + state.Reminder,
			PlayerUuid: player, SiteId: s.config.VoteSites[site].ID, At: timestamppb.New(now)}, now)
	})
}
