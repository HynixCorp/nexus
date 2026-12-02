package nexusctl

import (
	"context"
	"fmt"
	"os"
	"strings"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/encoding/protojson"
	"google.golang.org/protobuf/proto"
)

func listTournaments(c command, args []string) (operation, error) {
	req := &v1.ListTournamentsRequest{}
	c.flags.StringVar(&req.PageToken, "page-token", "", "start after this tournament ID")
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.tournaments.ListTournaments(ctx, connect.NewRequest(req)))
	}, nil
}

func getTournament(c command, args []string) (operation, error) {
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	req := &v1.GetTournamentRequest{TournamentId: c.arg()}
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.tournaments.GetTournament(ctx, connect.NewRequest(req)))
	}, nil
}

func createTournament(c command, args []string) (operation, error) {
	req := &v1.CreateTournamentRequest{Rules: &v1.TournamentRules{}}
	c.flags.StringVar(&req.PlayerUuid, "actor", "", "optional staff UUID to associate with the tournament")
	if err := parse(c, args, 2); err != nil {
		return nil, err
	}
	req.TournamentId = c.arg()
	if err := readRules(c.flags.Arg(1), req.Rules); err != nil {
		return nil, err
	}
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.tournaments.CreateTournament(ctx, connect.NewRequest(req)))
	}, nil
}

func tournamentDispute(c command, args []string) (operation, error) {
	if err := parse(c, args, 2); err != nil {
		return nil, err
	}
	req := &v1.GetTournamentDisputeRequest{TournamentId: c.arg(), MatchId: c.flags.Arg(1)}
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.tournaments.GetTournamentDispute(ctx, connect.NewRequest(req)))
	}, nil
}

func resolveTournament(c command, args []string) (operation, error) {
	req := &v1.ResolveTournamentMatchRequest{}
	c.flags.StringVar(&req.WinnerEntryId, "winner", "", "winning entry UUID (omit to record a double forfeit)")
	c.flags.StringVar(&req.Reason, "reason", "", "staff decision explanation")
	c.flags.StringVar(&req.PlayerUuid, "actor", "", "optional staff UUID to associate with the ruling")
	if err := parse(c, args, 2); err != nil {
		return nil, err
	}
	req.TournamentId, req.MatchId = c.arg(), c.flags.Arg(1)
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.tournaments.ResolveTournamentMatch(ctx, connect.NewRequest(req)))
	}, nil
}

func listEvents(c command, args []string) (operation, error) {
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.tournaments.ListSeasonalEvents(ctx, connect.NewRequest(&v1.ListSeasonalEventsRequest{})))
	}, nil
}

func putEvent(c command, args []string) (operation, error) {
	req := &v1.PutSeasonalEventRequest{}
	c.flags.BoolVar(&req.ConfirmLimitedMode, "confirm-limited-mode", false, "confirm scheduling an opt-in seasonal queue")
	cancel := c.flags.Bool("cancel", false, "cancel the given event ID instead of reading a rules file")
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	if *cancel {
		req.CancelEventId = c.arg()
	} else {
		req.Rules = &v1.SeasonalEventRules{}
		if err := readRules(c.arg(), req.Rules); err != nil {
			return nil, err
		}
	}
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.tournaments.PutSeasonalEvent(ctx, connect.NewRequest(req)))
	}, nil
}

func readRules(path string, rules proto.Message) error {
	data, err := os.ReadFile(path)
	if err != nil {
		return err
	}
	if err := protojson.Unmarshal(data, rules); err != nil {
		return fmt.Errorf("parse %s: %w", path, err)
	}
	return nil
}

func tournamentRows(msg proto.Message, row func(...string)) bool {
	tournaments := func(cups ...*v1.Tournament) {
		row("ID", "CUP", "GAME", "FORMAT", "STATUS", "START (UTC)")
		for _, cup := range cups {
			rules := cup.GetRules()
			row(cup.GetId(), rules.GetName(), rules.GetGame()+"/"+rules.GetMode(),
				strings.TrimPrefix(rules.GetFormat().String(), "TOURNAMENT_FORMAT_"),
				strings.TrimPrefix(cup.GetStatus().String(), "TOURNAMENT_STATUS_"), timestamp(rules.GetStartsAt()))
		}
	}
	events := func(items ...*v1.SeasonalEvent) {
		row("ID", "EVENT", "START (UTC)", "END (UTC)", "ACTIVE", "GOAL")
		for _, item := range items {
			event := item.GetRules()
			row(event.GetId(), event.GetName(), timestamp(event.GetStartsAt()), timestamp(event.GetEndsAt()),
				fmt.Sprint(item.GetActive()), fmt.Sprintf("%d/%d", item.GetProgress(), event.GetCommunityGoal()))
		}
	}
	match := func(m *v1.TournamentMatch) {
		row(m.GetId(), m.GetBracket(), m.GetFirstEntryId(), m.GetSecondEntryId(),
			fmt.Sprintf("%d-%d", m.GetFirstWins(), m.GetSecondWins()),
			strings.TrimPrefix(m.GetStatus().String(), "TOURNAMENT_MATCH_STATUS_"), m.GetWinnerEntryId())
	}
	matchHeader := func() { row("MATCH", "BRACKET", "FIRST", "SECOND", "SCORE", "STATUS", "WINNER") }
	switch value := msg.(type) {
	case *v1.ListTournamentsResponse:
		tournaments(value.Tournaments...)
		if value.NextPageToken != "" {
			row("NEXT PAGE TOKEN", value.NextPageToken)
		}
	case *v1.GetTournamentResponse:
		tournaments(value.Tournament)
		matchHeader()
		for _, m := range value.GetTournament().GetMatches() {
			match(m)
		}
	case *v1.CreateTournamentResponse:
		tournaments(value.Tournament)
	case *v1.GetTournamentDisputeResponse:
		matchHeader()
		match(value.Match)
		row("REPORTED BY", "REASON", "RESOLVED BY", "RULING")
		row(value.ReportedBy, value.Reason, value.ResolvedBy, value.ResolutionReason)
	case *v1.ResolveTournamentMatchResponse:
		matchHeader()
		match(value.Match)
	case *v1.ListSeasonalEventsResponse:
		events(value.Events...)
	case *v1.PutSeasonalEventResponse:
		events(value.Event)
	default:
		return false
	}
	return true
}
