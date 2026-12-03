package controlplane

import (
	"context"
	"slices"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
)

const (
	partySubject = "nexus.party."
	inviteTTL    = 5 * time.Minute
	maxPartySize = 64
)

type inviteRecord struct {
	Invitee *v1.PlayerRef `json:"invitee"`
	Expires time.Time     `json:"expires"`
}

func partyFor(tx transaction, player string) (*v1.Party, error) {
	membership, found, err := tx.get(partyMembers, player)
	if err != nil || !found {
		return nil, err
	}
	return readParty(tx, membership.group)
}

func readParty(tx transaction, id string) (*v1.Party, error) {
	leader, found, err := get[*v1.PlayerRef](tx, parties, id)
	if err != nil || !found {
		return nil, err
	}
	members, err := scan[*v1.PlayerRef](tx, partyMembers, id)
	if err != nil {
		return nil, err
	}
	party := &v1.Party{Id: id, Leader: leader, Members: []*v1.PlayerRef{leader}}
	for _, member := range members {
		if member.id != leader.Uuid {
			party.Members = append(party.Members, member.value)
		}
	}
	return party, nil
}

// GetParty returns the player's current party, if any.
func (s *Service) GetParty(ctx context.Context, req *connect.Request[v1.GetPartyRequest]) (*connect.Response[v1.GetPartyResponse], error) {
	id, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	response := &v1.GetPartyResponse{}
	err = s.store.Read(ctx, func(tx transaction) error {
		response.Party, err = partyFor(tx, id)
		return err
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

// InviteToParty creates a party if needed and records a time-limited invitation.
func (s *Service) InviteToParty(ctx context.Context, req *connect.Request[v1.InviteToPartyRequest]) (*connect.Response[v1.InviteToPartyResponse], error) {
	if s.socialPartyCommand != nil && identity(ctx).Role != "admin" {
		party, err := s.runSocialPartyCommand(ctx, req.Msg.LeaderUuid, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_INVITE, req.Msg.Invitee.GetUuid())
		return connect.NewResponse(&v1.InviteToPartyResponse{Party: party}), err
	}
	leaderID, err := playerID(req.Msg.LeaderUuid)
	if err != nil {
		return nil, err
	}
	invitee, err := playerReference(req.Msg.Invitee)
	if err != nil {
		return nil, err
	}
	if invitee.Uuid == leaderID {
		return nil, invalid("cannot invite yourself")
	}
	response := &v1.InviteToPartyResponse{}
	err = s.store.Write(ctx, func(tx transaction) error {
		if _, found, err := tx.get(partyMembers, invitee.Uuid); err != nil {
			return err
		} else if found {
			return rpcError(connect.CodeFailedPrecondition, "invitee already belongs to a party")
		}
		party, err := partyFor(tx, leaderID)
		if err != nil {
			return err
		}
		if party == nil {
			profile, _, err := get[*v1.PlayerProfile](tx, players, leaderID)
			if err != nil {
				return err
			}
			leader := &v1.PlayerRef{Uuid: leaderID, Name: profile.GetName()}
			party = &v1.Party{Id: uuid.NewString(), Leader: leader, Members: []*v1.PlayerRef{leader}}
			if err := put(tx, parties, party.Id, "", leader); err != nil {
				return err
			}
			if err := put(tx, partyMembers, leaderID, party.Id, leader); err != nil {
				return err
			}
		}
		if party.Leader.Uuid != leaderID {
			return rpcError(connect.CodePermissionDenied, "only the party leader can invite players")
		}
		if len(party.Members) >= maxPartySize {
			return rpcError(connect.CodeResourceExhausted, "party is full")
		}
		expires := s.now().Add(inviteTTL)
		if err := put(tx, partyInvites, memberKey(party.Id, invitee.Uuid), party.Id, inviteRecord{
			Invitee: invitee, Expires: expires,
		}); err != nil {
			return err
		}
		response.Party = party
		return queueEvent(tx, partySubject+party.Id, &v1.PartyEvent{
			PartyId: party.Id, Type: "invite", Actor: party.Leader, MemberUuids: []string{invitee.Uuid},
		})
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

// AcceptPartyInvite consumes an outstanding invitation and joins the party.
func (s *Service) AcceptPartyInvite(ctx context.Context, req *connect.Request[v1.AcceptPartyInviteRequest]) (*connect.Response[v1.AcceptPartyInviteResponse], error) {
	if s.socialPartyCommand != nil && identity(ctx).Role != "admin" {
		party, err := s.runSocialPartyCommand(ctx, req.Msg.PlayerUuid, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_ACCEPT, req.Msg.PartyId)
		return connect.NewResponse(&v1.AcceptPartyInviteResponse{Party: party}), err
	}
	player, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	if _, err := uuid.Parse(req.Msg.PartyId); err != nil {
		return nil, invalid("invalid party_id")
	}
	response := &v1.AcceptPartyInviteResponse{}
	err = s.store.Write(ctx, func(tx transaction) error {
		party, err := readParty(tx, req.Msg.PartyId)
		if err != nil {
			return err
		}
		if party == nil {
			return rpcError(connect.CodeNotFound, "party no longer exists")
		}
		current, found, err := tx.get(partyMembers, player)
		if err != nil {
			return err
		}
		if found {
			if current.group == party.Id {
				response.Party = party
				return nil
			}
			return rpcError(connect.CodeFailedPrecondition, "player already belongs to a party")
		}
		inviteID := memberKey(party.Id, player)
		invite, found, err := get[inviteRecord](tx, partyInvites, inviteID)
		if err != nil {
			return err
		}
		if !found || !s.now().Before(invite.Expires) {
			return rpcError(connect.CodePermissionDenied, "no active invitation")
		}
		if len(party.Members) >= maxPartySize {
			return rpcError(connect.CodeResourceExhausted, "party is full")
		}
		if err := tx.lockMatches(); err != nil {
			return err
		}
		for _, id := range []string{party.Leader.Uuid, player} {
			if err := cancelPartyTicket(tx, id, s.now()); err != nil {
				return err
			}
		}
		if err := put(tx, partyMembers, player, party.Id, invite.Invitee); err != nil {
			return err
		}
		if err := tx.remove(partyInvites, inviteID); err != nil {
			return err
		}
		party.Members = append(party.Members, invite.Invitee)
		response.Party = party
		return emitParty(tx, party, "join", invite.Invitee)
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

// LeaveParty removes a member or disbands the party if its leader leaves.
func (s *Service) LeaveParty(ctx context.Context, req *connect.Request[v1.LeavePartyRequest]) (*connect.Response[v1.LeavePartyResponse], error) {
	if s.socialPartyCommand != nil && identity(ctx).Role != "admin" {
		_, err := s.runSocialPartyCommand(ctx, req.Msg.PlayerUuid, v1.SocialPartyAction_SOCIAL_PARTY_ACTION_LEAVE, "")
		return connect.NewResponse(&v1.LeavePartyResponse{}), err
	}
	player, err := playerID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	err = s.store.Write(ctx, func(tx transaction) error {
		party, err := partyFor(tx, player)
		if err != nil || party == nil {
			return err
		}
		if err := tx.lockMatches(); err != nil {
			return err
		}
		if err := cancelPartyTicket(tx, player, s.now()); err != nil {
			return err
		}
		if party.Leader.Uuid == player {
			for _, table := range []table{partyMembers, partyInvites} {
				rows, err := tx.scan(table, party.Id)
				if err != nil {
					return err
				}
				for _, row := range rows {
					if err := tx.remove(table, row.id); err != nil {
						return err
					}
				}
			}
			if err := tx.remove(parties, party.Id); err != nil {
				return err
			}
			return emitParty(tx, party, "disband", party.Leader)
		}
		if err := tx.remove(partyMembers, player); err != nil {
			return err
		}
		index := slices.IndexFunc(party.Members, func(ref *v1.PlayerRef) bool { return ref.Uuid == player })
		return emitParty(tx, party, "leave", party.Members[index])
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.LeavePartyResponse{}), nil
}

func cancelPartyTicket(tx transaction, player string, now time.Time) error {
	removed, err := dequeueMatchTicket(tx, player, now)
	if err == nil && !removed {
		return rpcError(connect.CodeFailedPrecondition, "match assignment is already in progress")
	}
	return err
}

func emitParty(tx transaction, party *v1.Party, eventType string, actor *v1.PlayerRef) error {
	members := make([]string, 0, len(party.Members))
	for _, member := range party.Members {
		members = append(members, member.Uuid)
	}
	return queueEvent(tx, partySubject+party.Id, &v1.PartyEvent{
		PartyId: party.Id, Type: eventType, Actor: actor, MemberUuids: members,
	})
}

func (s *Service) expireInvites(ctx context.Context) error {
	return s.store.Write(ctx, func(tx transaction) error {
		invites, err := scan[inviteRecord](tx, partyInvites, "")
		if err != nil {
			return err
		}
		now := s.now()
		for _, invite := range invites {
			if !invite.value.Expires.After(now) {
				if err := tx.remove(partyInvites, invite.id); err != nil {
					return err
				}
			}
		}
		return nil
	})
}
