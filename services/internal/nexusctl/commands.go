package nexusctl

import (
	"context"
	"errors"
	"fmt"
	"io"
	"strings"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
	"google.golang.org/protobuf/proto"
)

type prepareOperation func(command, []string) (operation, error)

func apiCommand(name string, opts *options, stderr io.Writer) (command, prepareOperation) {
	switch name {
	case "tournaments list":
		return newCommand(name, "", opts, stderr), listTournaments
	case "tournaments get":
		return newCommand(name, " ID", opts, stderr), getTournament
	case "tournaments create":
		return newCommand(name, " ID RULES_JSON", opts, stderr), createTournament
	case "tournaments dispute":
		return newCommand(name, " TOURNAMENT_ID MATCH_ID", opts, stderr), tournamentDispute
	case "tournaments resolve":
		return newCommand(name, " TOURNAMENT_ID MATCH_ID", opts, stderr), resolveTournament
	case "events list":
		return newCommand(name, "", opts, stderr), listEvents
	case "events put":
		return newCommand(name, " EVENT_JSON | -cancel EVENT_ID", opts, stderr), putEvent
	case "growth analytics":
		return newCommand(name, "", opts, stderr), growthAnalytics
	case "growth announce":
		return newCommand(name, "", opts, stderr), growthAnnounce
	case "growth delete-player-data":
		return newCommand(name, " UUID", opts, stderr), growthDeletePlayerData
	case "servers list":
		return newCommand(name, "", opts, stderr), listServers
	case "realms list":
		return newCommand(name, "", opts, stderr), realmsList
	case "realms status":
		return newCommand(name, " NAME_OR_SERVER_ID", opts, stderr), realmStatus
	case "servers create":
		return newCommand(name, "", opts, stderr), createServer
	case "servers get", "servers start", "servers stop", "servers delete":
		return newCommand(name, " ID", opts, stderr), serverAction
	case "servers resolve":
		return newCommand(name, " HOSTNAME", opts, stderr), resolveHost
	case "templates list":
		return newCommand(name, "", opts, stderr), listTemplates
	case "queues", "queues list":
		return newCommand(name, "", opts, stderr), listQueues
	case "players roles get":
		return newCommand(name, " UUID", opts, stderr), getRoles
	case "players roles set":
		return newCommand(name, " UUID [ROLE ...]\n\nReplaces the player's complete role set. Roles: "+roles.List()+".\n"+
			"An operator token may grant any role, including owner. Staff ranks, highest first:\n"+
			"owner > admin > senior_moderator > moderator > helper. media, host and builder carry no rank.", opts, stderr), setRoles
	case "staff list":
		return newCommand(name, "\n\nLists players with a role. -role filters by one of: "+roles.List()+".", opts, stderr), listStaff
	default:
		return command{}, nil
	}
}

func parse(c command, args []string, positional int) error {
	if err := c.flags.Parse(args); err != nil {
		return err
	}
	return c.positional(positional)
}

type protoPointer[T any] interface {
	*T
	proto.Message
}

func response[T any, P protoPointer[T]](result *connect.Response[T], err error) (proto.Message, error) {
	if err != nil {
		return nil, err
	}
	return P(result.Msg), nil
}

func listServers(c command, args []string) (operation, error) {
	req := &v1.ListServersRequest{Page: &v1.PageRequest{}}
	c.flags.StringVar(&req.Search, "search", "", "search text")
	c.flags.StringVar(&req.OwnerUuid, "owner", "", "owner UUID")
	c.flags.StringVar(&req.ViewerUuid, "viewer", "", "viewer UUID")
	c.flags.BoolVar(&req.PublicOnly, "public", false, "list public servers only")
	c.flags.StringVar(&req.OrderBy, "order", "", "players_desc, created_desc, or name_asc")
	game := c.flags.String("game", "", "comma-separated game types")
	pageSize := c.flags.Int("page-size", 0, "page size (0 uses API default)")
	c.flags.StringVar(&req.Page.PageToken, "page-token", "", "continuation token")
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	if *pageSize < 0 || *pageSize > 1<<31-1 {
		return nil, errors.New("page size must fit a nonnegative 32-bit integer")
	}
	req.Page.PageSize = int32(*pageSize)
	if *game != "" {
		for _, value := range strings.Split(*game, ",") {
			value = strings.TrimSpace(value)
			if value == "" {
				return nil, errors.New("-game contains an empty game type")
			}
			req.GameTypes = append(req.GameTypes, value)
		}
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.server.ListServers(ctx, connect.NewRequest(req)))
	}, nil
}

func createServer(c command, args []string) (operation, error) {
	req := &v1.CreateServerRequest{Settings: make(map[string]string)}
	c.flags.StringVar(&req.TemplateId, "template", "", "server template ID (required)")
	c.flags.StringVar(&req.DisplayName, "name", "", "display name (required)")
	c.flags.StringVar(&req.Slug, "slug", "", "hostname slug")
	c.flags.StringVar(&req.Region, "region", "", "preferred region")
	c.flags.StringVar(&req.ActorUuid, "actor", "", "actor UUID")
	c.flags.StringVar(&req.Description, "description", "", "server description")
	visibility := c.flags.String("visibility", "", "public, unlisted, or private")
	c.flags.Func("setting", "server setting as key=value (repeatable)", func(s string) error {
		key, value, ok := strings.Cut(s, "=")
		if !ok || strings.TrimSpace(key) == "" {
			return errors.New("expected key=value")
		}
		req.Settings[key] = value
		return nil
	})
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	if strings.TrimSpace(req.TemplateId) == "" || strings.TrimSpace(req.DisplayName) == "" {
		return nil, errors.New("-template and -name are required")
	}
	if *visibility != "" {
		value, ok := v1.Visibility_value["VISIBILITY_"+strings.ToUpper(*visibility)]
		if !ok || value == 0 {
			return nil, fmt.Errorf("invalid -visibility %q", *visibility)
		}
		req.Visibility = v1.Visibility(value)
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.server.CreateServer(ctx, connect.NewRequest(req)))
	}, nil
}

func serverAction(c command, args []string) (operation, error) {
	var actor, reason string
	if c.name != "servers get" {
		c.flags.StringVar(&actor, "actor", "", "actor UUID")
	}
	if c.name == "servers start" || c.name == "servers stop" {
		c.flags.StringVar(&reason, "reason", "", "reason for the action")
	}
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	id := c.arg()
	if strings.TrimSpace(id) == "" {
		return nil, errors.New("server ID is required")
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		switch c.name {
		case "servers get":
			return response(a.server.GetServer(ctx, connect.NewRequest(&v1.GetServerRequest{Id: id})))
		case "servers start":
			return response(a.server.StartServer(ctx, connect.NewRequest(&v1.StartServerRequest{Id: id, ActorUuid: actor, Reason: reason})))
		case "servers stop":
			return response(a.server.StopServer(ctx, connect.NewRequest(&v1.StopServerRequest{Id: id, ActorUuid: actor, Reason: reason})))
		case "servers delete":
			return response(a.server.DeleteServer(ctx, connect.NewRequest(&v1.DeleteServerRequest{Id: id, ActorUuid: actor})))
		default:
			return nil, fmt.Errorf("unknown server action %q", c.name)
		}
	}, nil
}

func resolveHost(c command, args []string) (operation, error) {
	req := &v1.ResolveHostRequest{}
	c.flags.BoolVar(&req.IsPing, "ping", false, "resolve as a status ping (can wake a server)")
	c.flags.BoolVar(&req.IsLogin, "login", false, "resolve as a login (can wake a server)")
	c.flags.StringVar(&req.PlayerUuid, "player", "", "player UUID")
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	if req.IsPing && req.IsLogin {
		return nil, errors.New("-ping and -login are mutually exclusive")
	}
	req.Hostname = c.arg()
	if strings.TrimSpace(req.Hostname) == "" {
		return nil, errors.New("hostname is required")
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.server.ResolveHost(ctx, connect.NewRequest(req)))
	}, nil
}

func listTemplates(c command, args []string) (operation, error) {
	req := &v1.ListTemplatesRequest{}
	c.flags.StringVar(&req.ViewerUuid, "viewer", "", "viewer UUID")
	c.flags.BoolVar(&req.PlayerCreatableOnly, "player-creatable", false, "list player-creatable templates only")
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.template.ListTemplates(ctx, connect.NewRequest(req)))
	}, nil
}

func listQueues(c command, args []string) (operation, error) {
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.queue.GetQueues(ctx, connect.NewRequest(&v1.GetQueuesRequest{})))
	}, nil
}

func getRoles(c command, args []string) (operation, error) {
	if err := parse(c, args, 1); err != nil {
		return nil, err
	}
	id := c.arg()
	if strings.TrimSpace(id) == "" {
		return nil, errors.New("player UUID is required")
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.player.GetProfile(ctx, connect.NewRequest(&v1.GetProfileRequest{Uuid: id})))
	}, nil
}

// setRoles replaces a player's complete role set. Removing every role takes
// -clear, so a forgotten argument cannot demote someone.
func setRoles(c command, args []string) (operation, error) {
	req := &v1.SetPlayerRolesRequest{}
	c.flags.StringVar(&req.Reason, "reason", "", "note kept in the audit log")
	clear := c.flags.Bool("clear", false, "remove every role")
	if err := c.flags.Parse(args); err != nil {
		return nil, err
	}
	if c.flags.NArg() == 0 || strings.TrimSpace(c.arg()) == "" {
		return nil, errors.New("player UUID is required; run with -h for usage")
	}
	req.Uuid = c.arg()
	for _, value := range c.flags.Args()[1:] {
		for _, role := range strings.Split(value, ",") {
			if role = strings.TrimSpace(role); role == "" {
				return nil, errors.New("role names must not be empty")
			}
			if !roles.Known(role) {
				return nil, fmt.Errorf("unknown role %q; valid roles are %s", role, roles.List())
			}
			req.Roles = append(req.Roles, role)
		}
	}
	switch {
	case *clear && len(req.Roles) > 0:
		return nil, errors.New("-clear cannot be combined with roles")
	case !*clear && len(req.Roles) == 0:
		return nil, errors.New("name the complete role set (" + roles.List() + "), or pass -clear to remove every role")
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.player.SetPlayerRoles(ctx, connect.NewRequest(req)))
	}, nil
}

func listStaff(c command, args []string) (operation, error) {
	req := &v1.ListStaffRequest{}
	c.flags.StringVar(&req.Role, "role", "", "only players holding this role")
	if err := parse(c, args, 0); err != nil {
		return nil, err
	}
	if req.Role != "" && !roles.Known(req.Role) {
		return nil, fmt.Errorf("unknown role %q; valid roles are %s", req.Role, roles.List())
	}
	return func(ctx context.Context, a api) (proto.Message, error) {
		return response(a.player.ListStaff(ctx, connect.NewRequest(req)))
	}, nil
}
