package nexusctl

import (
	"context"
	"fmt"
	"slices"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

func realmsList(c command, args []string) (operation, error) {
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		servers, err := listOfficialRealms(ctx, a)
		return &v1.ListServersResponse{Servers: servers}, err
	}, nil
}

func realmStatus(c command, args []string) (operation, error) {
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		servers, err := listOfficialRealms(ctx, a)
		if err != nil {
			return nil, err
		}
		// Prefer the exact server ID over a realm key that happens to match it.
		for _, realm := range servers {
			if realm.Id == c.arg() {
				return &v1.GetServerResponse{Server: realm}, nil
			}
		}
		for _, realm := range servers {
			if realm.Slug == c.arg() {
				return &v1.GetServerResponse{Server: realm}, nil
			}
		}
		return nil, fmt.Errorf("official realm %q was not found", c.arg())
	}, nil
}

func listOfficialRealms(ctx context.Context, a api) ([]*v1.Server, error) {
	var realms []*v1.Server
	request := &v1.ListServersRequest{
		OfficialOnly: true, OrderBy: "name_asc", Page: &v1.PageRequest{PageSize: 200},
	}
	for {
		reply, err := a.server.ListServers(ctx, connect.NewRequest(request))
		if err != nil {
			return nil, err
		}
		for _, server := range reply.Msg.Servers {
			if slices.Contains(server.GetTags(), "official-realm") {
				realms = append(realms, server)
			}
		}
		next := reply.Msg.NextPageToken
		if next == "" {
			return realms, nil
		}
		if next == request.Page.PageToken {
			return nil, fmt.Errorf("server directory returned the same page twice")
		}
		request.Page.PageToken = next
	}
}
