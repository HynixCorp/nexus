package nexusctl

import (
	"context"
	"errors"
	"fmt"
	"io"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func economyCommand(name string, opts *options, stderr io.Writer) (command, prepareOperation) {
	switch name {
	case "economy grant", "economy revoke":
		return newCommand(name, " UUID ITEM_ID", opts, stderr), economyItem
	case "economy adjust":
		return newCommand(name, " UUID", opts, stderr), economyAdjust
	case "economy payouts":
		return newCommand(name, "", opts, stderr), economyPayouts
	default:
		return command{}, nil
	}
}

func economyAudit(c command) (key, reason *string) {
	key = c.flags.String("key", "", "unique idempotency key (reuse for retries)")
	reason = c.flags.String("reason", "", "reason recorded in the audit journal")
	return key, reason
}

func economyItem(c command, args []string) (operation, error) {
	key, reason := economyAudit(c)
	if err := parse(c, args, 2); err != nil {
		return nil, err
	}
	if *key == "" || *reason == "" {
		return nil, errors.New("-key and -reason are required")
	}
	player, item := c.arg(), c.flags.Arg(1)
	return func(ctx context.Context, api api) (proto.Message, error) {
		if c.name == "economy grant" {
			return response(api.economy.GrantEconomyItem(ctx, connect.NewRequest(&v1.GrantEconomyItemRequest{
				PlayerUuid: player, ItemId: item, Reason: *reason, IdempotencyKey: *key,
			})))
		}
		return response(api.economy.RevokeEconomyItem(ctx, connect.NewRequest(&v1.RevokeEconomyItemRequest{
			PlayerUuid: player, ItemId: item, Reason: *reason, IdempotencyKey: *key,
		})))
	}, nil
}

func economyAdjust(c command, args []string) (operation, error) {
	key, reason := economyAudit(c)
	currency := c.flags.String("currency", "", "coins or gems")
	delta := c.flags.Int64("delta", 0, "signed adjustment amount")
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	if *key == "" || *reason == "" || *delta == 0 {
		return nil, errors.New("-key, -reason and a nonzero -delta are required")
	}
	var denomination v1.EconomyCurrency
	switch *currency {
	case "coins":
		denomination = v1.EconomyCurrency_ECONOMY_CURRENCY_COINS
	case "gems":
		denomination = v1.EconomyCurrency_ECONOMY_CURRENCY_GEMS
	default:
		return nil, errors.New("-currency must be coins or gems")
	}
	return func(ctx context.Context, api api) (proto.Message, error) {
		return response(api.economy.AdjustEconomyBalance(ctx, connect.NewRequest(&v1.AdjustEconomyBalanceRequest{
			PlayerUuid: c.arg(), Currency: denomination, Delta: *delta, Reason: *reason, IdempotencyKey: *key,
		})))
	}, nil
}

func economyDate(raw string) (time.Time, error) {
	day, err := time.Parse(time.DateOnly, raw)
	if err == nil {
		return day, nil
	}
	if exact, err := time.Parse(time.RFC3339, raw); err == nil {
		return exact.UTC(), nil
	}
	return time.Time{}, fmt.Errorf("%q must be a UTC date or RFC3339 timestamp", raw)
}

func economyPayouts(c command, args []string) (operation, error) {
	from := c.flags.String("from", "", "inclusive UTC date or RFC3339 timestamp")
	until := c.flags.String("until", "", "exclusive UTC date or RFC3339 timestamp")
	code := c.flags.String("code", "", "optional creator code")
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	start, err := economyDate(*from)
	if err != nil {
		return nil, err
	}
	end, err := economyDate(*until)
	if err != nil {
		return nil, err
	}
	if !start.Before(end) {
		return nil, errors.New("-from must be earlier than -until")
	}
	return func(ctx context.Context, api api) (proto.Message, error) {
		return response(api.economy.GetCreatorPayouts(ctx, connect.NewRequest(&v1.GetCreatorPayoutsRequest{
			From: timestamppb.New(start), Until: timestamppb.New(end), CreatorCode: *code,
		})))
	}, nil
}

func economyRows(message proto.Message, row func(...string)) bool {
	switch msg := message.(type) {
	case *v1.GrantEconomyItemResponse:
		row("Granted")
	case *v1.RevokeEconomyItemResponse:
		row("Revoked")
	case *v1.AdjustEconomyBalanceResponse:
		row("PLAYER", "COINS", "GEMS")
		row(msg.Wallet.PlayerUuid, fmt.Sprint(msg.Wallet.Coins), fmt.Sprint(msg.Wallet.Gems))
	case *v1.GetCreatorPayoutsResponse:
		row("CODE", "CURRENCY", "GROSS (MINOR)", "REFUNDED (MINOR)", "PAYOUT (MINOR)")
		for _, p := range msg.Payouts {
			row(p.CreatorCode, p.Currency, fmt.Sprint(p.GrossMinor), fmt.Sprint(p.RefundedMinor), fmt.Sprint(p.PayoutMinor))
		}
	default:
		return false
	}
	return true
}
