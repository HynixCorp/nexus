package nexusctl

import (
	"context"
	"errors"
	"io"
	"strconv"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func progressionCommand(name string, opts *options, stderr io.Writer) (command, prepareOperation) {
	switch name {
	case "progression review-ranked":
		return newCommand(name, " SERVER_ID RESULT_ID clear|confirm", opts, stderr), reviewRanked
	case "progression remove-best-stat":
		return newCommand(name, " PLAYER_UUID GAME_TYPE STAT_KEY", opts, stderr), removeBestStat
	case "progression season start":
		return newCommand(name, " SEASON_ID", opts, stderr), startProgressionSeason
	case "progression season end":
		return newCommand(name, " SEASON_ID", opts, stderr), endProgressionSeason
	case "progression grant-xp", "progression reset":
		return newCommand(name, " PLAYER_UUID", opts, stderr), progressionPlayerAction
	default:
		return command{}, nil
	}
}

func removeBestStat(c command, args []string) (operation, error) {
	key := c.flags.String("key", "", "unique idempotency key (reuse for retries)")
	reason := c.flags.String("reason", "", "reason recorded in the audit journal")
	mode := c.flags.String("mode", "", "mode board (default game-wide)")
	period := c.flags.String("period", "all-time", "all-time, daily, weekly, monthly, or season")
	season := c.flags.String("season", "", "season ID (defaults to the active season)")
	if err := parse(c, args, 3); err != nil {
		return nil, err
	}
	if *key == "" || *reason == "" {
		return nil, errors.New("-key and -reason are required")
	}
	periods := map[string]v1.ProgressionPeriod{
		"all-time": v1.ProgressionPeriod_PROGRESSION_PERIOD_ALL_TIME,
		"daily":    v1.ProgressionPeriod_PROGRESSION_PERIOD_DAILY,
		"weekly":   v1.ProgressionPeriod_PROGRESSION_PERIOD_WEEKLY,
		"monthly":  v1.ProgressionPeriod_PROGRESSION_PERIOD_MONTHLY,
		"season":   v1.ProgressionPeriod_PROGRESSION_PERIOD_SEASON,
	}
	selected, ok := periods[*period]
	if !ok || (*season != "" && *period != "season") {
		return nil, errors.New("invalid -period, or -season supplied without -period season")
	}
	a := c.flags.Args()
	req := &v1.RemoveBestStatEntryRequest{
		PlayerUuid: a[0], GameType: a[1], StatKey: a[2], Mode: *mode, Period: selected, SeasonId: *season,
		Reason: *reason, IdempotencyKey: *key,
	}
	return func(ctx context.Context, api api) (proto.Message, error) {
		return response(api.progression.RemoveBestStatEntry(ctx, connect.NewRequest(req)))
	}, nil
}

func reviewRanked(c command, args []string) (operation, error) {
	reason := c.flags.String("reason", "", "reason for the review decision")
	if err := parse(c, args, 3); err != nil {
		return nil, err
	}
	a := c.flags.Args()
	if *reason == "" || (a[2] != "clear" && a[2] != "confirm") {
		return nil, errors.New("supply -reason and clear or confirm")
	}
	return func(ctx context.Context, api api) (proto.Message, error) {
		return response(api.progression.ReviewRankedResult(ctx, connect.NewRequest(&v1.ReviewRankedResultRequest{
			ServerId: a[0], ResultId: a[1], Decision: a[2], Reason: *reason,
		})))
	}, nil
}

func startProgressionSeason(c command, args []string) (operation, error) {
	name := c.flags.String("name", "", "season display name")
	start := c.flags.String("starts", "", "RFC3339 start time (default now)")
	end := c.flags.String("ends", "", "RFC3339 end time")
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	if *name == "" || *end == "" {
		return nil, errors.New("-name and -ends are required")
	}
	endAt, err := time.Parse(time.RFC3339, *end)
	if err != nil {
		return nil, errors.New("-ends must be an RFC3339 timestamp")
	}
	spec := &v1.ProgressionSeason{Id: c.arg(), DisplayName: *name, EndsAt: timestamppb.New(endAt)}
	if *start != "" {
		startAt, err := time.Parse(time.RFC3339, *start)
		if err != nil {
			return nil, errors.New("-starts must be an RFC3339 timestamp")
		}
		if !startAt.Before(endAt) {
			return nil, errors.New("start time must precede end time")
		}
		spec.StartsAt = timestamppb.New(startAt)
	}
	req := &v1.StartProgressionSeasonRequest{Season: spec}
	return func(ctx context.Context, api api) (proto.Message, error) {
		return response(api.progression.StartProgressionSeason(ctx, connect.NewRequest(req)))
	}, nil
}

func endProgressionSeason(c command, args []string) (operation, error) {
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	req := &v1.EndProgressionSeasonRequest{SeasonId: c.arg()}
	return func(ctx context.Context, api api) (proto.Message, error) {
		return response(api.progression.EndProgressionSeason(ctx, connect.NewRequest(req)))
	}, nil
}

func progressionPlayerAction(c command, args []string) (operation, error) {
	key := c.flags.String("key", "", "unique idempotency key (reuse for retries)")
	reason := c.flags.String("reason", "", "reason recorded in the audit journal")
	var xp *int64
	if c.name == "progression grant-xp" {
		xp = c.flags.Int64("xp", 0, "positive XP grant")
	}
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	if *key == "" || *reason == "" {
		return nil, errors.New("-key and -reason are required")
	}
	id := c.arg()
	if xp != nil {
		if *xp <= 0 {
			return nil, errors.New("-xp must be positive")
		}
		return func(ctx context.Context, api api) (proto.Message, error) {
			return response(api.progression.GrantProgressionXp(ctx, connect.NewRequest(&v1.GrantProgressionXpRequest{
				PlayerUuid: id, IdempotencyKey: *key, Reason: *reason, Xp: *xp,
			})))
		}, nil
	}
	return func(ctx context.Context, api api) (proto.Message, error) {
		return response(api.progression.ResetProgression(ctx, connect.NewRequest(&v1.ResetProgressionRequest{
			PlayerUuid: id, IdempotencyKey: *key, Reason: *reason,
		})))
	}, nil
}

func progressionRows(message proto.Message, row func(...string)) bool {
	seasonRows := func(s *v1.ProgressionSeason) {
		row("ID", "NAME", "START", "END")
		row(s.GetId(), s.GetDisplayName(), timestamp(s.GetStartsAt()), timestamp(s.GetEndsAt()))
	}
	switch v := message.(type) {
	case *v1.StartProgressionSeasonResponse:
		seasonRows(v.Season)
	case *v1.EndProgressionSeasonResponse:
		seasonRows(v.Season)
	case *v1.GrantProgressionXpResponse:
		row("LEVEL", "TOTAL XP", "LEVEL XP", "NEXT LEVEL XP")
		row(number(v.Level.GetLevel()), strconv.FormatInt(v.Level.GetTotalXp(), 10),
			strconv.FormatInt(v.Level.GetLevelXp(), 10), strconv.FormatInt(v.Level.GetNextLevelXp(), 10))
	case *v1.ReviewRankedResultResponse:
		row("Ranked result review", v.Decision)
	case *v1.ResetProgressionResponse:
		row("Progression reset")
	case *v1.RemoveBestStatEntryResponse:
		if v.Removed {
			row("Best stat entry removed")
		} else {
			row("No best stat entry found")
		}
	default:
		return false
	}
	return true
}
