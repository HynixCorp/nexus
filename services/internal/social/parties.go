package social

import (
	"context"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/google/uuid"
)

func (s *Service) partyLimit(ctx context.Context, leader string) (int32, error) {
	if s.deps.SupporterRank == nil || len(s.cfg.SupporterPartySizes) == 0 {
		return int32(s.cfg.PartySize), nil
	}
	rank, err := s.deps.SupporterRank(ctx, leader)
	return int32(max(s.cfg.PartySize, s.cfg.SupporterPartySizes[rank])), err
}

func (s *Service) partyView(ctx context.Context, party *v1.Party) (*v1.SocialParty, error) {
	if party == nil {
		return nil, nil
	}
	limit, err := s.partyLimit(ctx, party.Leader.Uuid)
	return &v1.SocialParty{Id: party.Id, Leader: party.Leader, Members: party.Members, SizeLimit: limit}, err
}

func (s *Service) GetSocialParty(ctx context.Context, req *connect.Request[v1.GetSocialPartyRequest]) (*connect.Response[v1.GetSocialPartyResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	reply := &v1.GetSocialPartyResponse{}
	var party *v1.Party
	err = s.deps.Parties.Read(ctx, func(tx PartyTransaction) error {
		party, err = tx.For(actor.Uuid)
		if err != nil {
			return err
		}
		reply.Invitations, err = tx.Invitations(actor.Uuid, s.now())
		return err
	})
	if err == nil {
		reply.Party, err = s.partyView(ctx, party)
	}
	return connect.NewResponse(reply), err
}

func (s *Service) ChangeSocialParty(ctx context.Context, req *connect.Request[v1.ChangeSocialPartyRequest]) (*connect.Response[v1.ChangeSocialPartyResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	party, err := s.changeParty(ctx, actor, req.Msg)
	return connect.NewResponse(&v1.ChangeSocialPartyResponse{Party: party}), err
}

func (s *Service) changeParty(ctx context.Context, actor *v1.PlayerRef, request *v1.ChangeSocialPartyRequest) (*v1.SocialParty, error) {
	var target *v1.PlayerRef
	var err error
	switch request.Action {
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_INVITE, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_KICK,
		v1.SocialPartyAction_SOCIAL_PARTY_ACTION_PROMOTE:
		target, err = s.target(ctx, request.Target)
		if err != nil {
			return nil, err
		}
		if target.Uuid == actor.Uuid {
			return nil, invalid("choose another player")
		}
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_ACCEPT, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_DENY:
		if _, idErr := playerID(request.Target); idErr != nil {
			target, err = s.target(ctx, request.Target)
			if err != nil {
				return nil, err
			}
		}
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_CHAT:
		if err := s.checkChat(ctx, actor, request.Text); err != nil {
			return nil, err
		}
	}

	if request.Action == v1.SocialPartyAction_SOCIAL_PARTY_ACTION_WARP {
		return s.warpParty(ctx, actor)
	}
	change := partyChange{actor: actor, target: target, request: request, now: s.now()}
	var result *v1.SocialParty
	err = s.update(ctx, func(socialTx transaction) error {
		switch request.Action {
		case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_INVITE:
			if err := allowRate(socialTx, actor.Uuid, "requests", change.now, rateWindow, s.cfg.RequestLimit); err != nil {
				return err
			}
		case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_CHAT:
			if err := allowRate(socialTx, actor.Uuid, "messages", change.now, s.cfg.MessageWindow, s.cfg.MessageLimit); err != nil {
				return err
			}
		}
		return s.deps.Parties.Write(ctx, func(parties PartyTransaction) error {
			party, limit, err := s.applyParty(ctx, socialTx, parties, change)
			if err == nil && party != nil {
				result = &v1.SocialParty{Id: party.Id, Leader: party.Leader, Members: party.Members, SizeLimit: limit}
			}
			return err
		})
	})
	return result, err
}

type partyChange struct {
	actor, target *v1.PlayerRef
	request       *v1.ChangeSocialPartyRequest
	now           time.Time
}

func (s *Service) applyParty(ctx context.Context, socialTx transaction, tx PartyTransaction, change partyChange) (*v1.Party, int32, error) {
	actor, target, r, now := change.actor, change.target, change.request, change.now
	current, err := tx.For(actor.Uuid)
	if err != nil {
		return nil, 0, err
	}
	if r.Action == v1.SocialPartyAction_SOCIAL_PARTY_ACTION_ACCEPT || r.Action == v1.SocialPartyAction_SOCIAL_PARTY_ACTION_DENY {
		return s.answerPartyInvite(ctx, socialTx, tx, current, change)
	}

	if current == nil {
		switch r.Action {
		case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_CREATE, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_INVITE:
		case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_LEAVE:
			return nil, 0, nil
		default:
			return nil, 0, precondition("you do not belong to a party")
		}
	}
	next := current
	created := current == nil
	if created {
		next = &v1.Party{Id: uuid.NewString(), Leader: actor, Members: []*v1.PlayerRef{actor}}
	}
	if next.Leader.Uuid != actor.Uuid && partyLeaderAction(r.Action) {
		return nil, 0, denied("only the party leader can do that")
	}
	limit, err := s.partyLimit(ctx, next.Leader.Uuid)
	if err != nil {
		return nil, 0, err
	}
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_PARTY_CHANGED, actor, memberIDs(next.Members)...)
	event.GroupId = next.Id
	switch r.Action {
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_CREATE:
		if !created {
			return current, limit, nil
		}
		return next, limit, tx.Set(nil, next, now)
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_INVITE:
		if err := partyContact(socialTx, actor.Uuid, target.Uuid); err != nil {
			return nil, 0, err
		}
		other, err := tx.For(target.Uuid)
		if err != nil {
			return nil, 0, err
		}
		if other != nil {
			return nil, 0, precondition("this player already belongs to a party")
		}
		if len(next.Members) >= int(limit) {
			return nil, 0, exhausted("party is full")
		}
		if created {
			if err := tx.Set(nil, next, now); err != nil {
				return nil, 0, err
			}
		}
		if err := tx.Invite(next.Id, actor, target, now.Add(s.cfg.InviteTTL)); err != nil {
			return nil, 0, err
		}
		event.Kind = v1.SocialEventKind_SOCIAL_EVENT_KIND_PARTY_INVITE
		event.RecipientUuids = []string{target.Uuid}
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_LEAVE, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_DISBAND:
		if actor.Uuid == next.Leader.Uuid {
			next, event.Text = nil, "disband"
		} else {
			next, err = partyWithout(current, actor.Uuid)
			event.Text = "leave"
		}
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_KICK:
		next, err = partyWithout(current, target.Uuid)
		event.Actor, event.Text = target, "kick"
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_PROMOTE:
		next, err = partyWithout(current, target.Uuid)
		if err == nil {
			next.Leader = target
			next.Members = append([]*v1.PlayerRef{target}, next.Members...)
			limit, err = s.partyLimit(ctx, target.Uuid)
			if err == nil && len(next.Members) > int(limit) {
				err = precondition("the new leader's party limit is too small")
			}
			event.Actor, event.Text = target, "promote"
		}
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_CHAT:
		event.Kind = v1.SocialEventKind_SOCIAL_EVENT_KIND_PARTY_CHAT
		event.Text = strings.TrimSpace(r.Text)
		event.RecipientUuids, err = chatTargets(socialTx, actor.Uuid, event.RecipientUuids)
	default:
		return nil, 0, invalid("unknown party action")
	}
	if err != nil {
		return nil, 0, err
	}
	if next != current && !created {
		if err := tx.Set(current, next, now); err != nil {
			return nil, 0, err
		}
	}
	if len(event.RecipientUuids) > 0 {
		err = tx.Emit(eventSubject, event)
	}
	return next, limit, err
}

func partyLeaderAction(action v1.SocialPartyAction) bool {
	switch action {
	case v1.SocialPartyAction_SOCIAL_PARTY_ACTION_INVITE, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_KICK,
		v1.SocialPartyAction_SOCIAL_PARTY_ACTION_PROMOTE, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_DISBAND,
		v1.SocialPartyAction_SOCIAL_PARTY_ACTION_WARP:
		return true
	default:
		return false
	}
}

func (s *Service) answerPartyInvite(ctx context.Context, socialTx transaction, tx PartyTransaction, current *v1.Party, change partyChange) (*v1.Party, int32, error) {
	actor, now, request := change.actor, change.now, change.request
	id, err := playerID(request.Target)
	if change.target != nil {
		invitations, err := tx.Invitations(actor.Uuid, now)
		if err != nil {
			return nil, 0, err
		}
		for _, invite := range invitations {
			if invite.GetSender().GetUuid() == change.target.Uuid {
				id = invite.GroupId
				break
			}
		}
		if id == "" {
			return nil, 0, denied("no active invitation")
		}
	} else if err != nil {
		return nil, 0, invalid("a valid party ID or leader name is required")
	}
	if request.Action == v1.SocialPartyAction_SOCIAL_PARTY_ACTION_DENY {
		err := tx.RemoveInvite(id, actor.Uuid)
		if current == nil || err != nil {
			return current, 0, err
		}
		limit, err := s.partyLimit(ctx, current.Leader.Uuid)
		return current, limit, err
	}
	if current != nil {
		if current.Id == id {
			limit, err := s.partyLimit(ctx, current.Leader.Uuid)
			return current, limit, err
		}
		return nil, 0, precondition("you already belong to a party")
	}
	invites, err := tx.Invitations(actor.Uuid, now)
	if err != nil {
		return nil, 0, err
	}
	if !slices.ContainsFunc(invites, func(invite *v1.SocialInvitation) bool { return invite.GroupId == id }) {
		return nil, 0, denied("no active invitation")
	}
	party, err := tx.ByID(id)
	if err != nil {
		return nil, 0, err
	}
	if party == nil {
		return nil, 0, missing("party was not found")
	}
	if err := partyContact(socialTx, party.Leader.Uuid, actor.Uuid); err != nil {
		return nil, 0, err
	}
	limit, err := s.partyLimit(ctx, party.Leader.Uuid)
	if err != nil {
		return nil, 0, err
	}
	if len(party.Members) >= int(limit) {
		return nil, 0, exhausted("party is full")
	}
	next := &v1.Party{Id: id, Leader: party.Leader, Members: append(slices.Clone(party.Members), actor)}
	if err := tx.Set(party, next, now); err != nil {
		return nil, 0, err
	}
	if err := tx.RemoveInvite(id, actor.Uuid); err != nil {
		return nil, 0, err
	}
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_PARTY_CHANGED, actor, memberIDs(next.Members)...)
	event.GroupId, event.Text = id, "join"
	return next, limit, tx.Emit(eventSubject, event)
}

func partyWithout(party *v1.Party, member string) (*v1.Party, error) {
	i := slices.IndexFunc(party.Members, func(ref *v1.PlayerRef) bool { return ref.Uuid == member })
	if i < 0 {
		return nil, missing("player is not in this party")
	}
	return &v1.Party{Id: party.Id, Leader: party.Leader, Members: slices.Delete(slices.Clone(party.Members), i, i+1)}, nil
}

func partyContact(tx transaction, a, b string) error {
	unavailable, err := blocked(tx, a, b)
	if unavailable {
		return denied("this player is unavailable")
	}
	return err
}

func memberIDs(refs []*v1.PlayerRef) []string {
	ids := make([]string, len(refs))
	for i, ref := range refs {
		ids[i] = ref.Uuid
	}
	return ids
}

func chatTargets(tx transaction, actor string, targets []string) ([]string, error) {
	result := make([]string, 0, len(targets))
	for _, target := range targets {
		prohibited, err := blocked(tx, actor, target)
		if err != nil {
			return nil, err
		}
		if !prohibited {
			result = append(result, target)
		}
	}
	return result, nil
}

func (s *Service) warp(ctx context.Context, socialTx transaction, party *v1.Party, actor *v1.PlayerRef, now time.Time) error {
	server := s.deps.Directory.Location(actor.Uuid).GetServerId()
	if server == "" {
		return precondition("join a server first")
	}
	var targets []string
	for _, member := range party.Members {
		location := s.deps.Directory.Location(member.Uuid)
		if member.Uuid != actor.Uuid && location != nil && location.ServerId != server {
			targets = append(targets, member.Uuid)
		}
	}
	var err error
	targets, err = chatTargets(socialTx, actor.Uuid, targets)
	if err != nil || len(targets) == 0 {
		return err
	}
	_, _, joinable, err := s.deps.Directory.Server(ctx, server, targets)
	if err != nil {
		return err
	}
	if !joinable {
		return precondition("your party cannot join this server")
	}
	event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_PARTY_WARP, actor, targets...)
	event.GroupId, event.ServerId = party.Id, server
	return s.addEvent(socialTx, event)
}

func (s *Service) EnqueueSocialParty(ctx context.Context, req *connect.Request[v1.EnqueueSocialPartyRequest]) (*connect.Response[v1.EnqueueSocialPartyResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	roster := []*v1.PlayerRef{actor}
	err = s.deps.Parties.Read(ctx, func(tx PartyTransaction) error {
		party, err := tx.For(actor.Uuid)
		if err != nil || party == nil {
			return err
		}
		if party.Leader.Uuid != actor.Uuid {
			return denied("only the party leader can queue")
		}
		roster = party.Members
		return nil
	})
	if err != nil {
		return nil, err
	}
	for _, member := range roster {
		if s.deps.Directory.Location(member.Uuid).GetServerId() == "" {
			return nil, precondition("all party members must be connected to a server")
		}
	}
	ticket, err := s.deps.Parties.Enqueue(ctx, &v1.EnqueueRequest{Players: roster, GameType: req.Msg.GameType,
		Mode: req.Msg.Mode, Region: req.Msg.Region})
	return connect.NewResponse(&v1.EnqueueSocialPartyResponse{Ticket: ticket}), err
}

func (s *Service) warpParty(ctx context.Context, actor *v1.PlayerRef) (*v1.SocialParty, error) {
	assigned, err := s.deps.Parties.HasAssignment(ctx, actor.Uuid)
	if err != nil {
		return nil, err
	}
	if assigned {
		return nil, precondition("a match assignment is already in progress")
	}
	var view *v1.SocialParty
	err = s.update(ctx, func(socialTx transaction) error {
		var party *v1.Party
		err := s.deps.Parties.Read(ctx, func(tx PartyTransaction) error {
			var err error
			party, err = tx.For(actor.Uuid)
			return err
		})
		if err != nil {
			return err
		}
		if party == nil || party.Leader.Uuid != actor.Uuid {
			return denied("only the party leader can warp the party")
		}
		view, err = s.partyView(ctx, party)
		if err != nil {
			return err
		}
		return s.warp(ctx, socialTx, party, actor, s.now())
	})
	return view, err
}

// FollowLeader moves eligible online followers after an observed leader switch.
func (s *Service) FollowLeader(ctx context.Context, player *v1.PlayerRef) error {
	var leader bool
	err := s.deps.Parties.Read(ctx, func(tx PartyTransaction) error {
		party, err := tx.For(player.Uuid)
		leader = party.GetLeader().GetUuid() == player.Uuid && len(party.GetMembers()) > 1
		return err
	})
	if err != nil || !leader {
		return err
	}
	_, err = s.warpParty(ctx, player)
	if connect.CodeOf(err) == connect.CodeFailedPrecondition || connect.CodeOf(err) == connect.CodePermissionDenied {
		return nil
	}
	return err
}

// ChangeLegacyParty applies social party rules after the PlayerService has
// authenticated the caller. Both services operate on the same party records.
func (s *Service) ChangeLegacyParty(ctx context.Context, claims platform.Claims, request *v1.ChangeSocialPartyRequest) (*v1.SocialParty, error) {
	actor, err := s.actor(context.WithValue(ctx, identityKey{}, claims), request.ActorUuid)
	if err != nil {
		return nil, err
	}
	return s.changeParty(ctx, actor, request)
}
