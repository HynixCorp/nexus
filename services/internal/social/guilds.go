package social

import (
	"context"
	"regexp"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

type guildMembership struct {
	GuildID string
	Since   time.Time
}

func guildFor(tx transaction, player string) (*v1.SocialGuild, error) {
	membership, exists, err := load[guildMembership](tx, key{"guild-player", player, ""})
	if err != nil || !exists {
		return nil, err
	}
	return guildByID(tx, membership.GuildID)
}

func guildByID(tx transaction, id string) (*v1.SocialGuild, error) {
	guild, _, err := load[*v1.SocialGuild](tx, key{"guild", "", id})
	return guild, err
}

func findGuild(tx transaction, query string) (*v1.SocialGuild, error) {
	if id, err := playerID(query); err == nil {
		return guildByID(tx, id)
	}
	if !validText(query, 32) || query == "" {
		return nil, invalid("enter a guild name, tag or ID")
	}
	id, exists, err := load[string](tx, key{"guild-name", "", strings.ToLower(query)})
	if err != nil || !exists {
		return nil, err
	}
	return guildByID(tx, id)
}

func guildRole(guild *v1.SocialGuild, player string) v1.GuildRole {
	for _, member := range guild.GetMembers() {
		if member.Player.Uuid == player {
			return member.Role
		}
	}
	return v1.GuildRole_GUILD_ROLE_UNSPECIFIED
}

func (s *Service) GetSocialGuild(ctx context.Context, req *connect.Request[v1.GetSocialGuildRequest]) (*connect.Response[v1.GetSocialGuildResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	result := &v1.GetSocialGuildResponse{}
	err = s.store.read(ctx, func(tx transaction) error {
		result.Guild, err = guildFor(tx, actor.Uuid)
		if err != nil {
			return err
		}
		invites, err := list[*v1.SocialInvitation](tx, "guild-invite", actor.Uuid)
		if err != nil {
			return err
		}
		now := s.now()
		for _, invite := range invites {
			if !invite.ExpiresAt.AsTime().After(now) {
				continue
			}
			group, err := guildByID(tx, invite.GroupId)
			if err != nil {
				return err
			}
			if group != nil {
				result.Invitations = append(result.Invitations, invite)
			}
		}
		if guildRole(result.Guild, actor.Uuid) >= v1.GuildRole_GUILD_ROLE_OFFICER {
			result.JoinRequests, err = list[*v1.PlayerRef](tx, "guild-request", result.Guild.Id)
		}
		return err
	})
	return connect.NewResponse(result), err
}

func (s *Service) ChangeSocialGuild(ctx context.Context, req *connect.Request[v1.ChangeSocialGuildRequest]) (*connect.Response[v1.ChangeSocialGuildResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	var target *v1.PlayerRef
	switch req.Msg.Action {
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_INVITE, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_APPROVE_JOIN,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DENY_JOIN, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_KICK,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_PROMOTE, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DEMOTE,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_TRANSFER:
		target, err = s.target(ctx, req.Msg.Target)
		if err != nil {
			return nil, err
		}
		if target.Uuid == actor.Uuid {
			return nil, invalid("choose another player")
		}
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_CHAT:
		if err := s.checkChat(ctx, actor, req.Msg.Text); err != nil {
			return nil, err
		}
	}
	result := &v1.ChangeSocialGuildResponse{}
	err = s.update(ctx, func(tx transaction) error {
		result.Guild, err = s.changeGuild(tx, actor, target, req.Msg, s.now())
		return err
	})
	return connect.NewResponse(result), err
}

func (s *Service) changeGuild(tx transaction, actor, target *v1.PlayerRef, r *v1.ChangeSocialGuildRequest, now time.Time) (*v1.SocialGuild, error) {
	current, err := guildFor(tx, actor.Uuid)
	if err != nil {
		return nil, err
	}
	switch r.Action {
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_CREATE, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_ACCEPT_INVITE,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_REQUEST_JOIN, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DENY_INVITE:
		return s.joinGuild(tx, actor, current, r, now)
	}
	if current == nil {
		return nil, precondition("you do not belong to a guild")
	}
	role := guildRole(current, actor.Uuid)
	recipients := guildMemberIDs(current)
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED, actor, recipients...)
	event.GroupId = current.Id
	if role < requiredGuildRole(r.Action) {
		return nil, denied("your guild role cannot perform that action")
	}

	switch r.Action {
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_INVITE:
		if err := s.inviteGuild(tx, current, actor, target, now); err != nil {
			return nil, err
		}
		return current, nil
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_APPROVE_JOIN, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DENY_JOIN:
		return s.answerGuildRequest(tx, current, actor, target, r.Action, now)
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_KICK:
		targetRole := guildRole(current, target.Uuid)
		if targetRole == 0 {
			return nil, missing("player is not in your guild")
		}
		if targetRole >= role {
			return nil, denied("you cannot kick this guild member")
		}
		if err := removeGuildMember(tx, current, target.Uuid); err != nil {
			return nil, err
		}
		event.Actor, event.Text = target, "kick"
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_PROMOTE, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DEMOTE,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_TRANSFER:
		if err := changeGuildRole(current, actor.Uuid, target.Uuid, r.Action); err != nil {
			return nil, err
		}
		event.Actor, event.Text = target, "role"
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_LEAVE:
		if role == v1.GuildRole_GUILD_ROLE_MASTER {
			return nil, precondition("transfer ownership or disband the guild")
		}
		if err := removeGuildMember(tx, current, actor.Uuid); err != nil {
			return nil, err
		}
		event.Text = "leave"
		if err := s.addEvent(tx, event); err != nil {
			return nil, err
		}
		return nil, persistGuild(tx, current)
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DISBAND:
		event.Text = "disband"
		if err := s.addEvent(tx, event); err != nil {
			return nil, err
		}
		return nil, disbandGuild(tx, current)
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_SET_MOTD:
		if !validText(r.Text, 280) {
			return nil, invalid("the MOTD must be at most 280 bytes")
		}
		current.Motd = strings.TrimSpace(r.Text)
		event.Text = "motd"
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_CHAT:
		if err := allowRate(tx, actor.Uuid, "messages", now, s.cfg.MessageWindow, s.cfg.MessageLimit); err != nil {
			return nil, err
		}
		event.Kind, event.Text = v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHAT, strings.TrimSpace(r.Text)
		event.GuildTag = current.Tag
		event.RecipientUuids, err = chatTargets(tx, actor.Uuid, recipients)
		if err != nil {
			return nil, err
		}
		return current, s.addEvent(tx, event)
	default:
		return nil, invalid("unknown guild action")
	}
	if err := s.addEvent(tx, event); err != nil {
		return nil, err
	}
	return current, persistGuild(tx, current)
}

func requiredGuildRole(action v1.SocialGuildAction) v1.GuildRole {
	switch action {
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_PROMOTE, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DEMOTE,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_TRANSFER, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DISBAND:
		return v1.GuildRole_GUILD_ROLE_MASTER
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_INVITE, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_APPROVE_JOIN,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DENY_JOIN, v1.SocialGuildAction_SOCIAL_GUILD_ACTION_SET_MOTD,
		v1.SocialGuildAction_SOCIAL_GUILD_ACTION_KICK:
		return v1.GuildRole_GUILD_ROLE_OFFICER
	default:
		return v1.GuildRole_GUILD_ROLE_MEMBER
	}
}

func (s *Service) joinGuild(tx transaction, actor *v1.PlayerRef, current *v1.SocialGuild, r *v1.ChangeSocialGuildRequest, now time.Time) (*v1.SocialGuild, error) {
	if r.Action == v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DENY_INVITE {
		id, err := playerID(r.Target)
		if err != nil {
			return nil, invalid("a valid guild ID is required")
		}
		return current, tx.remove(key{"guild-invite", actor.Uuid, id})
	}
	if current != nil {
		if r.Action == v1.SocialGuildAction_SOCIAL_GUILD_ACTION_ACCEPT_INVITE && current.Id == r.Target {
			return current, nil
		}
		return nil, precondition("you already belong to a guild")
	}
	switch r.Action {
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_CREATE:
		return s.createGuild(tx, actor, r.Name, r.Tag, now)
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_REQUEST_JOIN:
		return nil, s.requestGuild(tx, actor, r.Target, now)
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_ACCEPT_INVITE:
		return s.acceptGuildInvite(tx, actor, r.Target, now)
	default:
		return nil, invalid("unknown guild action")
	}
}

var guildNamePattern = regexp.MustCompile(`^[A-Za-z0-9][A-Za-z0-9 -]{1,22}[A-Za-z0-9]$`)
var guildTagPattern = regexp.MustCompile(`^[A-Z0-9]{2,5}$`)
var guildWordSeparator = regexp.MustCompile(`[^a-z0-9]`)

func (s *Service) createGuild(tx transaction, actor *v1.PlayerRef, name, tag string, now time.Time) (*v1.SocialGuild, error) {
	name = strings.Join(strings.Fields(name), " ")
	tag = strings.ToUpper(strings.TrimSpace(tag))
	if !guildNamePattern.MatchString(name) || !guildTagPattern.MatchString(tag) ||
		s.forbiddenGuildText(name) || s.forbiddenGuildText(tag) {
		return nil, invalid("choose an allowed guild name (3–24 characters) and tag (2–5 letters or numbers)")
	}
	guild := &v1.SocialGuild{Id: uuid.NewString(), Name: name, Tag: tag, Level: 1}
	for _, label := range []string{strings.ToLower(name), strings.ToLower(tag)} {
		k := key{"guild-name", "", label}
		other, exists, err := load[string](tx, k)
		if err != nil {
			return nil, err
		}
		if exists && other != guild.Id {
			return nil, rpcError(connect.CodeAlreadyExists, "the guild name or tag is in use")
		}
		if err := save(tx, k, guild.Id, time.Time{}); err != nil {
			return nil, err
		}
	}
	if err := addGuildMember(tx, guild, actor, v1.GuildRole_GUILD_ROLE_MASTER, now); err != nil {
		return nil, err
	}
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED, actor, actor.Uuid)
	event.GroupId, event.Text = guild.Id, "create"
	return guild, s.addEvent(tx, event)
}

func (s *Service) forbiddenGuildText(value string) bool {
	clean := func(raw string) string {
		return guildWordSeparator.ReplaceAllString(strings.ToLower(raw), "")
	}
	name := clean(value)
	for _, words := range [][]string{s.cfg.ReservedWords, s.cfg.Profanity} {
		for _, word := range words {
			if word = clean(word); word != "" && strings.Contains(name, word) {
				return true
			}
		}
	}
	return false
}

func (s *Service) inviteGuild(tx transaction, guild *v1.SocialGuild, actor, target *v1.PlayerRef, now time.Time) error {
	if err := eligibleGuildJoin(tx, guild, actor.Uuid, target.Uuid, s.cfg.GuildSize); err != nil {
		return err
	}
	k := key{"guild-invite", target.Uuid, guild.Id}
	if invite, found, err := tx.get(k); err != nil || found && invite.expires.After(now) {
		return err
	}
	if err := allowRate(tx, actor.Uuid, "requests", now, rateWindow, s.cfg.RequestLimit); err != nil {
		return err
	}
	expires := now.Add(s.cfg.InviteTTL)
	invite := &v1.SocialInvitation{GroupId: guild.Id, Sender: actor, ExpiresAt: timestamppb.New(expires)}
	if err := save(tx, k, invite, expires); err != nil {
		return err
	}
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_INVITE, actor, target.Uuid)
	event.GroupId, event.Text = guild.Id, guild.Name
	return s.addEvent(tx, event)
}

func (s *Service) acceptGuildInvite(tx transaction, actor *v1.PlayerRef, id string, now time.Time) (*v1.SocialGuild, error) {
	if _, err := playerID(id); err != nil {
		return nil, invalid("a valid guild ID is required")
	}
	k := key{"guild-invite", actor.Uuid, id}
	invite, found, err := load[*v1.SocialInvitation](tx, k)
	if err != nil {
		return nil, err
	}
	if !found || !invite.ExpiresAt.AsTime().After(now) {
		return nil, denied("no active invitation")
	}
	guild, err := guildByID(tx, id)
	if err != nil {
		return nil, err
	}
	if guild == nil || guildRole(guild, invite.Sender.Uuid) < v1.GuildRole_GUILD_ROLE_OFFICER {
		return nil, denied("no active invitation")
	}
	if err := eligibleGuildJoin(tx, guild, invite.Sender.Uuid, actor.Uuid, s.cfg.GuildSize); err != nil {
		return nil, err
	}
	return guild, s.memberJoined(tx, guild, actor, now)
}

func (s *Service) requestGuild(tx transaction, actor *v1.PlayerRef, target string, now time.Time) error {
	guild, err := findGuild(tx, target)
	if err != nil {
		return err
	}
	if guild == nil {
		return missing("guild was not found")
	}
	if len(guild.Members) >= s.cfg.GuildSize {
		return exhausted("guild is full")
	}
	var officers []string
	for _, member := range guild.Members {
		if member.Role >= v1.GuildRole_GUILD_ROLE_OFFICER {
			officers = append(officers, member.Player.Uuid)
		}
	}
	officers, err = chatTargets(tx, actor.Uuid, officers)
	if err != nil {
		return err
	}
	if len(officers) == 0 {
		return denied("join requests are unavailable")
	}
	k := key{"guild-request", guild.Id, actor.Uuid}
	if _, found, err := tx.get(k); err != nil || found {
		return err
	}
	pending, err := tx.list("guild-request", guild.Id)
	if err != nil {
		return err
	}
	if len(pending) >= s.cfg.GuildSize {
		return exhausted("the guild's request list is full")
	}
	if err := allowRate(tx, actor.Uuid, "requests", now, rateWindow, s.cfg.RequestLimit); err != nil {
		return err
	}
	if err := save(tx, k, actor, time.Time{}); err != nil {
		return err
	}
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_JOIN_REQUEST, actor, officers...)
	event.GroupId, event.Text = guild.Id, guild.Name
	return s.addEvent(tx, event)
}

func (s *Service) answerGuildRequest(tx transaction, guild *v1.SocialGuild, officer, target *v1.PlayerRef, action v1.SocialGuildAction, now time.Time) (*v1.SocialGuild, error) {
	k := key{"guild-request", guild.Id, target.Uuid}
	if action == v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DENY_JOIN {
		return guild, tx.remove(k)
	}
	if _, found, err := tx.get(k); err != nil || !found {
		if err != nil {
			return nil, err
		}
		return nil, missing("join request was not found")
	}
	if err := eligibleGuildJoin(tx, guild, officer.Uuid, target.Uuid, s.cfg.GuildSize); err != nil {
		return nil, err
	}
	return guild, s.memberJoined(tx, guild, target, now)
}

func eligibleGuildJoin(tx transaction, guild *v1.SocialGuild, inviter, player string, limit int) error {
	if err := partyContact(tx, inviter, player); err != nil {
		return err
	}
	if _, exists, err := tx.get(key{"guild-player", player, ""}); err != nil || exists {
		if err != nil {
			return err
		}
		return precondition("this player already belongs to a guild")
	}
	if len(guild.Members) >= limit {
		return exhausted("guild is full")
	}
	return nil
}

func (s *Service) memberJoined(tx transaction, guild *v1.SocialGuild, actor *v1.PlayerRef, now time.Time) error {
	if err := addGuildMember(tx, guild, actor, v1.GuildRole_GUILD_ROLE_MEMBER, now); err != nil {
		return err
	}
	if err := removeRecords(tx, key{"guild-invite", actor.Uuid, guild.Id}, key{"guild-request", guild.Id, actor.Uuid}); err != nil {
		return err
	}
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_GUILD_CHANGED, actor, guildMemberIDs(guild)...)
	event.GroupId, event.Text = guild.Id, "join"
	return s.addEvent(tx, event)
}

func changeGuildRole(guild *v1.SocialGuild, actor, target string, action v1.SocialGuildAction) error {
	var from, to *v1.GuildMember
	for _, member := range guild.Members {
		switch member.Player.Uuid {
		case actor:
			from = member
		case target:
			to = member
		}
	}
	if to == nil {
		return missing("player is not in your guild")
	}
	switch action {
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_PROMOTE:
		to.Role = v1.GuildRole_GUILD_ROLE_OFFICER
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_DEMOTE:
		to.Role = v1.GuildRole_GUILD_ROLE_MEMBER
	case v1.SocialGuildAction_SOCIAL_GUILD_ACTION_TRANSFER:
		from.Role, to.Role = v1.GuildRole_GUILD_ROLE_OFFICER, v1.GuildRole_GUILD_ROLE_MASTER
	}
	return nil
}

func addGuildMember(tx transaction, guild *v1.SocialGuild, player *v1.PlayerRef, role v1.GuildRole, now time.Time) error {
	if err := save(tx, key{"guild-player", player.Uuid, ""}, guildMembership{guild.Id, now}, time.Time{}); err != nil {
		return err
	}
	guild.Members = append(guild.Members, &v1.GuildMember{Player: player, Role: role})
	return persistGuild(tx, guild)
}

func removeGuildMember(tx transaction, guild *v1.SocialGuild, player string) error {
	guild.Members = slices.DeleteFunc(guild.Members, func(member *v1.GuildMember) bool { return member.Player.Uuid == player })
	return tx.remove(key{"guild-player", player, ""})
}

func disbandGuild(tx transaction, guild *v1.SocialGuild) error {
	if err := removeRecords(tx, key{"guild", "", guild.Id}, key{"guild-name", "", strings.ToLower(guild.Name)},
		key{"guild-name", "", strings.ToLower(guild.Tag)}); err != nil {
		return err
	}
	for _, member := range guild.Members {
		if err := tx.remove(key{"guild-player", member.Player.Uuid, ""}); err != nil {
			return err
		}
	}
	rows, err := tx.list("guild-request", guild.Id)
	if err != nil {
		return err
	}
	for _, row := range rows {
		if err := tx.remove(row.key); err != nil {
			return err
		}
	}
	return nil
}

func guildMemberIDs(guild *v1.SocialGuild) []string {
	players := make([]string, 0, len(guild.Members))
	for _, member := range guild.Members {
		players = append(players, member.Player.Uuid)
	}
	return players
}

func persistGuild(tx transaction, guild *v1.SocialGuild) error {
	return save(tx, key{"guild", "", guild.Id}, guild, time.Time{})
}
