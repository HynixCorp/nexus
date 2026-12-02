package nexusctl

import (
	"context"
	"errors"
	"strconv"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

func growthAnalytics(c command, args []string) (operation, error) {
	var from, until string
	c.flags.StringVar(&from, "from", "", "first UTC date (YYYY-MM-DD)")
	c.flags.StringVar(&until, "until", "", "exclusive UTC end date (YYYY-MM-DD)")
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	if from == "" || until == "" {
		return nil, errors.New("growth analytics requires -from and -until")
	}
	return func(ctx context.Context, client api) (proto.Message, error) {
		res, err := client.growth.GetGrowthAnalytics(ctx, connect.NewRequest(&v1.GetGrowthAnalyticsRequest{
			FromDay: from, UntilDay: until,
		}))
		if err != nil {
			return nil, err
		}
		return res.Msg, nil
	}, nil
}

func growthAnnounce(c command, args []string) (operation, error) {
	var title, description, key, kind string
	c.flags.StringVar(&kind, "kind", "", "highlight or season")
	c.flags.StringVar(&title, "title", "", "announcement title")
	c.flags.StringVar(&description, "description", "", "announcement body")
	c.flags.StringVar(&key, "key", "", "stable idempotency key for this announcement")
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	var category v1.GrowthAnnouncementKind
	switch kind {
	case "highlight":
		category = v1.GrowthAnnouncementKind_GROWTH_ANNOUNCEMENT_KIND_HIGHLIGHT
	case "season":
		category = v1.GrowthAnnouncementKind_GROWTH_ANNOUNCEMENT_KIND_SEASON
	default:
		return nil, errors.New("growth announce requires -kind highlight or -kind season")
	}
	if title == "" || description == "" || key == "" {
		return nil, errors.New("growth announce requires -title, -description and -key")
	}
	return func(ctx context.Context, client api) (proto.Message, error) {
		res, err := client.growth.PublishGrowthAnnouncement(ctx, connect.NewRequest(&v1.PublishGrowthAnnouncementRequest{
			Kind: category, Title: title, Description: description, IdempotencyKey: key,
		}))
		if err != nil {
			return nil, err
		}
		return res.Msg, nil
	}, nil
}

func growthNumber(n int64) string { return strconv.FormatInt(n, 10) }

func growthDeletePlayerData(c command, args []string) (operation, error) {
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	req := &v1.DeleteGrowthPlayerDataRequest{PlayerUuid: c.flags.Arg(0)}
	return func(ctx context.Context, client api) (proto.Message, error) {
		return response(client.growth.DeleteGrowthPlayerData(ctx, connect.NewRequest(req)))
	}, nil
}
