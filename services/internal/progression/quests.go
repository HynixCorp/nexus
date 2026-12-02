package progression

import (
	"cmp"
	"context"
	"slices"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func questPeriodName(period v1.ProgressionPeriod) string {
	if period == weekly {
		return "weekly"
	}
	return "daily"
}

func (s *Service) questPools(period v1.ProgressionPeriod) map[string][]QuestRule {
	pools := make(map[string][]QuestRule)
	for _, rule := range s.config.Quests {
		if rule.Period == questPeriodName(period) {
			pools[rule.Game] = append(pools[rule.Game], rule)
		}
	}
	return pools
}

func pickQuest(pool []QuestRule, seed, exclude string) (QuestRule, bool) {
	var chosen QuestRule
	var best string
	for _, rule := range pool {
		if rule.ID == exclude {
			continue
		}
		key := stableID(seed, rule.ID)
		if best == "" || key < best {
			chosen, best = rule, key
		}
	}
	return chosen, best != ""
}

func (s *Service) questsAt(tx transaction, id string, period v1.ProgressionPeriod, at time.Time) (questPeriod, string, error) {
	bucket, end := calendar(period, at)
	key := questPeriodName(period) + ":" + bucket
	current, exists, err := load[questPeriod](tx, "quest", id, key)
	if exists || err != nil {
		return current, key, err
	}
	current.Ends = end
	for game, pool := range s.questPools(period) {
		seed := stableID(id, key, game)
		rule, _ := pickQuest(pool, seed, "")
		current.Assignments = append(current.Assignments, assignment{ID: stableID(seed, rule.ID), Rule: rule})
	}
	slices.SortFunc(current.Assignments, func(a, b assignment) int { return cmp.Compare(a.Rule.Game, b.Rule.Game) })
	return current, key, save(tx, "quest", id, key, current)
}

func (s *Service) questProto(q assignment, period v1.ProgressionPeriod, end time.Time) *v1.ProgressionQuest {
	hasAlternative := len(s.questPools(period)[q.Rule.Game]) > 1
	return &v1.ProgressionQuest{Id: q.ID, DefinitionId: q.Rule.ID, DisplayName: q.Rule.Name, Period: period,
		GameType: q.Rule.Game, Mode: q.Rule.Mode, StatKey: q.Rule.Stat, Progress: q.Progress, Target: q.Rule.Target,
		ExpiresAt: timestamppb.New(end), Reward: q.Rule.Reward.proto(), Claimed: q.Claimed,
		CanReroll: hasAlternative && !q.Rerolled && q.Progress < q.Rule.Target}
}

func (s *Service) progressQuests(tx transaction, m match, id string) error {
	for _, period := range []v1.ProgressionPeriod{daily, weekly} {
		set, key, err := s.questsAt(tx, id, period, m.At)
		if err != nil {
			return err
		}
		changed := false
		for i := range set.Assignments {
			q := &set.Assignments[i]
			delta := m.Stats[id][q.Rule.Stat]
			if q.Progress >= q.Rule.Target || delta <= 0 || !q.Rule.matches(m.Game, m.Mode) ||
				(q.Rerolled && m.At.Before(q.RerolledAt)) {
				continue
			}
			q.Progress = min(q.Rule.Target, add(q.Progress, delta))
			changed = true
			if q.Progress == q.Rule.Target && s.now().Before(set.Ends) {
				event := &v1.ProgressionEvent{PlayerUuid: id, Quest: s.questProto(*q, period, set.Ends),
					Kind: v1.ProgressionEventKind_PROGRESSION_EVENT_KIND_QUEST_COMPLETED}
				if err := emit(tx, event, "quest", m.At, q.ID); err != nil {
					return err
				}
			}
		}
		if changed {
			if err := save(tx, "quest", id, key, set); err != nil {
				return err
			}
		}
	}
	return nil
}

func (s *Service) GetQuests(ctx context.Context, req *connect.Request[v1.GetQuestsRequest]) (*connect.Response[v1.GetQuestsResponse], error) {
	id, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	if req.Msg.GameType != "" && !labelPattern.MatchString(req.Msg.GameType) {
		return nil, invalid("invalid game_type")
	}
	at, result := s.now(), new(v1.GetQuestsResponse)
	err = s.store.write(ctx, func(tx transaction) error {
		for _, period := range []v1.ProgressionPeriod{daily, weekly} {
			set, _, err := s.questsAt(tx, id, period, at)
			if err != nil {
				return err
			}
			for _, q := range set.Assignments {
				if req.Msg.GameType == "" || q.Rule.Game == "" || q.Rule.Game == req.Msg.GameType {
					result.Quests = append(result.Quests, s.questProto(q, period, set.Ends))
				}
			}
		}
		return nil
	})
	return respond(result, err)
}

func (s *Service) RerollQuest(ctx context.Context, req *connect.Request[v1.RerollQuestRequest]) (*connect.Response[v1.RerollQuestResponse], error) {
	id, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	result, err := s.changeQuest(ctx, id, req.Msg.QuestId, true)
	return respond(&v1.RerollQuestResponse{Quest: result}, err)
}

func (s *Service) ClaimQuest(ctx context.Context, req *connect.Request[v1.ClaimQuestRequest]) (*connect.Response[v1.ClaimQuestResponse], error) {
	id, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	result, err := s.changeQuest(ctx, id, req.Msg.QuestId, false)
	return respond(&v1.ClaimQuestResponse{Quest: result}, err)
}

func (s *Service) changeQuest(ctx context.Context, id, questID string, reroll bool) (*v1.ProgressionQuest, error) {
	if len(questID) != 64 {
		return nil, invalid("invalid quest_id")
	}
	var result *v1.ProgressionQuest
	at := s.now()
	err := s.store.write(ctx, func(tx transaction) error {
		if !reroll {
			prior, exists, err := load[v1.ProgressionQuest](tx, "receipt", id, "quest:"+questID)
			if err != nil {
				return err
			}
			if exists {
				result = &prior
				return nil
			}
		}
		for _, period := range []v1.ProgressionPeriod{daily, weekly} {
			set, key, err := s.questsAt(tx, id, period, at)
			if err != nil {
				return err
			}
			for index, q := range set.Assignments {
				if reroll && q.PreviousID == questID {
					result = s.questProto(q, period, set.Ends)
					return nil
				}
				if q.ID != questID {
					continue
				}
				if reroll {
					next, err := s.reroll(q, period, at)
					if err != nil {
						return err
					}
					q = next
				} else {
					if err := s.claimQuest(tx, id, q, at); err != nil {
						return err
					}
					q.Claimed = true
				}
				result = s.questProto(q, period, set.Ends)
				if !reroll {
					if err := save(tx, "receipt", id, "quest:"+questID, result); err != nil {
						return err
					}
				}
				set.Assignments[index] = q
				return save(tx, "quest", id, key, set)
			}
		}
		return missing("current quest assignment not found")
	})
	return result, err
}

func (s *Service) reroll(q assignment, period v1.ProgressionPeriod, at time.Time) (assignment, error) {
	if q.Rerolled || q.Progress >= q.Rule.Target {
		return assignment{}, precondition("quest cannot be rerolled")
	}
	seed := stableID(q.ID, "reroll")
	rule, found := pickQuest(s.questPools(period)[q.Rule.Game], seed, q.Rule.ID)
	if !found {
		return assignment{}, precondition("quest has no reroll alternative")
	}
	// Match times are stored at microsecond precision (ingestion and PostgreSQL), so the reroll
	// boundary must be too; otherwise a match in the same microsecond would look earlier.
	return assignment{ID: stableID(seed, rule.ID), PreviousID: q.ID, Rule: rule, Rerolled: true,
		RerolledAt: at.Truncate(time.Microsecond)}, nil
}

func (s *Service) claimQuest(tx transaction, id string, q assignment, at time.Time) error {
	if q.Progress < q.Rule.Target {
		return precondition("quest is incomplete")
	}
	if s.economy == nil {
		return rpcError(connect.CodeUnavailable, "progression rewards are unavailable")
	}
	_, err := queueReward(tx, id, stableID("quest", q.ID), q.Rule.Name, q.Rule.Reward, at)
	return err
}
