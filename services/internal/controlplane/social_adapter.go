package controlplane

import (
	"context"
	"encoding/json"
	"errors"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/social"
	"github.com/jackc/pgx/v5"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// SocialDirectory exposes the existing player directory and catalog to SocialService.
type SocialDirectory struct {
	Service *Service
	Bus     *NATSBus
}

// Locations snapshots unexpired locations after the player watch has synchronized.
func (d SocialDirectory) Locations() (map[string]*v1.PlayerLocation, bool) {
	if d.Bus == nil || !d.Bus.playerSync.Load() || !d.Bus.conn.IsConnected() {
		return nil, false
	}
	d.Bus.mu.Lock()
	defer d.Bus.mu.Unlock()
	now := time.Now()
	result := make(map[string]*v1.PlayerLocation, len(d.Bus.players))
	for id, entry := range d.Bus.players {
		if entry.expires.After(now) {
			result[id] = entry.location
		}
	}
	return result, true
}

// Location returns the current location or nil when disconnected.
func (d SocialDirectory) Location(id string) *v1.PlayerLocation {
	if d.Bus == nil || !d.Bus.playerSync.Load() || !d.Bus.conn.IsConnected() {
		return nil
	}
	d.Bus.mu.Lock()
	defer d.Bus.mu.Unlock()
	entry := d.Bus.players[id]
	if entry.expires.After(time.Now()) {
		return entry.location
	}
	return nil
}

// Lookup finds a known Minecraft player by UUID or current case-insensitive name.
func (d SocialDirectory) Lookup(ctx context.Context, query string) (*v1.PlayerRef, error) {
	id, idErr := playerID(query)
	if idErr == nil {
		if location := d.Location(id); location != nil {
			return location.Player, nil
		}
	}
	if idErr != nil {
		current, _ := d.Locations()
		var known *v1.PlayerLocation
		for _, location := range current {
			if strings.EqualFold(location.GetPlayer().GetName(), query) &&
				(known == nil || location.GetSessionStartedAt().AsTime().After(known.GetSessionStartedAt().AsTime())) {
				known = location
			}
		}
		if known != nil {
			return known.Player, nil
		}
	}
	var profile *v1.PlayerProfile
	err := d.Service.store.Read(ctx, func(tx transaction) error {
		if idErr == nil {
			var err error
			profile, _, err = get[*v1.PlayerProfile](tx, players, id)
			return err
		}
		// Latest login wins if Minecraft has reassigned a name to a new UUID.
		if pg, ok := tx.(postgresTx); ok {
			var document []byte
			err := pg.tx.QueryRow(ctx, `SELECT document FROM players WHERE lower(document->>'name') = lower($1)
				ORDER BY COALESCE((document->'last_seen'->>'seconds')::bigint, 0) DESC, id LIMIT 1`, query).Scan(&document)
			if errors.Is(err, pgx.ErrNoRows) {
				return nil
			}
			if err != nil {
				return err
			}
			return json.Unmarshal(document, &profile)
		}
		rows, err := scan[*v1.PlayerProfile](tx, players, "")
		if err != nil {
			return err
		}
		for _, row := range rows {
			candidate := row.value
			if strings.EqualFold(candidate.Name, query) && (profile == nil ||
				candidate.GetLastSeen().AsTime().After(profile.GetLastSeen().AsTime())) {
				profile = candidate
			}
		}
		return nil
	})
	if err != nil || profile == nil {
		return nil, err
	}
	return &v1.PlayerRef{Uuid: profile.Uuid, Name: profile.Name}, nil
}

// Server checks visibility, readiness and available slots for a roster.
func (d SocialDirectory) Server(ctx context.Context, id string, viewers []string) (string, bool, bool, error) {
	response, err := d.Service.GetServer(ctx, connect.NewRequest(&v1.GetServerRequest{Id: id}))
	if connect.CodeOf(err) == connect.CodeNotFound {
		return "", false, false, nil
	}
	if err != nil {
		return "", false, false, err
	}
	server := response.Msg.GetServer()
	switch server.GetVisibility() {
	case v1.Visibility_VISIBILITY_PRIVATE:
		for _, viewer := range viewers {
			if server.OwnerUuid != viewer && !slices.Contains(server.MemberUuids, viewer) {
				return "", false, false, nil
			}
		}
	case v1.Visibility_VISIBILITY_PUBLIC, v1.Visibility_VISIBILITY_UNLISTED:
	default:
		return "", false, false, nil
	}
	if server.Phase != v1.ServerPhase_SERVER_PHASE_READY {
		return server.GameType, true, false, nil
	}
	for _, live := range d.Service.bus.Servers() {
		event := live.Event
		if event.GetServerId() != id || !proto.Equal(server.Address, event.GetAddress()) {
			continue
		}
		hb := event.GetHeartbeat()
		open := hb.GetOpenSlots()
		if hb.GetGameState() == v1.GameState_GAME_STATE_IN_GAME || hb.GetGameState() == v1.GameState_GAME_STATE_ENDING {
			open = 0
		}
		for _, id := range viewers {
			if slices.ContainsFunc(hb.GetPlayers(), func(p *v1.PlayerRef) bool { return p.Uuid == id }) {
				open++
			}
		}
		return server.GameType, true, int(open) >= len(viewers), nil
	}
	return server.GameType, true, false, nil
}

// SocialParties gives SocialService access to the existing party and ticket records.
type SocialParties struct{ Service *Service }

// Read observes a stable party snapshot.
func (p SocialParties) Read(ctx context.Context, apply func(social.PartyTransaction) error) error {
	return p.Service.store.Read(ctx, func(tx transaction) error { return apply(socialPartyTx{tx}) })
}

// Write serializes roster mutations with matchmaking validation.
func (p SocialParties) Write(ctx context.Context, apply func(social.PartyTransaction) error) error {
	return p.Service.store.Write(ctx, func(tx transaction) error {
		if err := tx.lockMatches(); err != nil {
			return err
		}
		return apply(socialPartyTx{tx})
	})
}

// Enqueue delegates to the existing ticket API with its authoritative roster check.
func (p SocialParties) Enqueue(ctx context.Context, request *v1.EnqueueRequest) (*v1.EnqueueResponse, error) {
	response, err := p.Service.Enqueue(ctx, connect.NewRequest(request))
	if err != nil {
		return nil, err
	}
	return response.Msg, nil
}

// HasAssignment reports whether matchmaking currently owns the roster transfer.
func (p SocialParties) HasAssignment(ctx context.Context, player string) (bool, error) {
	resp, err := p.Service.GetTicket(ctx, connect.NewRequest(&v1.GetTicketRequest{PlayerUuid: player}))
	if err != nil {
		return false, err
	}
	return resp.Msg.TicketId != "" && resp.Msg.Position == 0, nil
}

type socialPartyTx struct{ tx transaction }

func (p socialPartyTx) For(player string) (*v1.Party, error) {
	entry, exists, err := p.tx.get(partyMembers, player)
	if err != nil || !exists {
		return nil, err
	}
	return p.ByID(entry.group)
}

type orderedPartyMember struct {
	*v1.PlayerRef
	JoinedAt time.Time `json:"social_joined_at"`
}

func (p socialPartyTx) ByID(id string) (*v1.Party, error) {
	leader, found, err := get[*v1.PlayerRef](p.tx, parties, id)
	if err != nil || !found {
		return nil, err
	}
	members, err := scan[orderedPartyMember](p.tx, partyMembers, id)
	if err != nil {
		return nil, err
	}
	slices.SortStableFunc(members, func(a, b record[orderedPartyMember]) int {
		return a.value.JoinedAt.Compare(b.value.JoinedAt)
	})
	party := &v1.Party{Id: id, Leader: leader, Members: []*v1.PlayerRef{leader}}
	for _, member := range members {
		if member.id != leader.Uuid {
			party.Members = append(party.Members, member.value.PlayerRef)
		}
	}
	return party, nil
}

func (p socialPartyTx) Invitations(player string, now time.Time) ([]*v1.SocialInvitation, error) {
	var rows []record[inviteRecord]
	if pg, ok := p.tx.(postgresTx); ok {
		result, err := pg.tx.Query(pg.ctx, `SELECT group_id, document FROM party_invites
			WHERE document->'invitee'->>'uuid' = $1 ORDER BY id`, player)
		if err != nil {
			return nil, err
		}
		rows, err = pgx.CollectRows(result, func(row pgx.CollectableRow) (record[inviteRecord], error) {
			var entry record[inviteRecord]
			var payload []byte
			err := row.Scan(&entry.group, &payload)
			if err == nil {
				err = json.Unmarshal(payload, &entry.value)
			}
			return entry, err
		})
		if err != nil {
			return nil, err
		}
	} else {
		var err error
		rows, err = scan[inviteRecord](p.tx, partyInvites, "")
		if err != nil {
			return nil, err
		}
	}
	var invitations []*v1.SocialInvitation
	for _, row := range rows {
		if row.value.Invitee.GetUuid() != player || !row.value.Expires.After(now) {
			continue
		}
		leader, found, err := get[*v1.PlayerRef](p.tx, parties, row.group)
		if err != nil {
			return nil, err
		}
		if found {
			invitations = append(invitations, &v1.SocialInvitation{GroupId: row.group,
				Sender: leader, ExpiresAt: timestamppb.New(row.value.Expires)})
		}
	}
	return invitations, nil
}

func (p socialPartyTx) Invite(group string, _, target *v1.PlayerRef, expires time.Time) error {
	return put(p.tx, partyInvites, memberKey(group, target.Uuid), group, inviteRecord{Invitee: target, Expires: expires})
}

func (p socialPartyTx) RemoveInvite(group, player string) error {
	return p.tx.remove(partyInvites, memberKey(group, player))
}

func (p socialPartyTx) Set(previous, next *v1.Party, now time.Time) error {
	prior := map[string]bool{}
	for _, member := range previous.GetMembers() {
		prior[member.Uuid] = true
	}
	members := map[string]bool{}
	for _, member := range next.GetMembers() {
		members[member.Uuid] = true
	}
	// An active assignment owns its roster until its arrival deadline. A waiting
	// ticket is cancelled if the party's membership or leadership changes.
	for _, player := range append(memberIDsForParty(previous), memberIDsForParty(next)...) {
		removed, err := dequeueMatchTicket(p.tx, player, now)
		if err != nil {
			return err
		}
		if !removed {
			return rpcError(connect.CodeFailedPrecondition, "match assignment is already in progress")
		}
	}
	for player := range prior {
		if !members[player] {
			if err := p.tx.remove(partyMembers, player); err != nil {
				return err
			}
		}
	}
	if next == nil {
		invites, err := p.tx.scan(partyInvites, previous.Id)
		if err != nil {
			return err
		}
		for _, row := range invites {
			if err := p.tx.remove(partyInvites, row.id); err != nil {
				return err
			}
		}
		return p.tx.remove(parties, previous.Id)
	}
	if err := put(p.tx, parties, next.Id, "", next.Leader); err != nil {
		return err
	}
	for _, member := range next.Members {
		if !prior[member.Uuid] {
			if err := put(p.tx, partyMembers, member.Uuid, next.Id, orderedPartyMember{member, now}); err != nil {
				return err
			}
		}
	}
	return nil
}

func memberIDsForParty(party *v1.Party) []string {
	ids := make([]string, 0, len(party.GetMembers()))
	for _, member := range party.GetMembers() {
		ids = append(ids, member.Uuid)
	}
	return ids
}

func (p socialPartyTx) Emit(subject string, event *v1.SocialEvent) error {
	return queueEvent(p.tx, subject, event)
}

type socialPartyCommand func(context.Context, platform.Claims, *v1.ChangeSocialPartyRequest) (*v1.SocialParty, error)

// UseSocialPartyCommands applies social party rules to legacy party mutations
// after the normal PlayerService authorization has run.
func (s *Service) UseSocialPartyCommands(command socialPartyCommand) {
	s.socialPartyCommand = command
}

func (s *Service) runSocialPartyCommand(ctx context.Context, actor string, action v1.SocialPartyAction, target string) (*v1.Party, error) {
	party, err := s.socialPartyCommand(ctx, identity(ctx), &v1.ChangeSocialPartyRequest{ActorUuid: actor, Action: action, Target: target})
	if err != nil || party == nil {
		return nil, err
	}
	return &v1.Party{Id: party.Id, Leader: party.Leader, Members: party.Members}, nil
}
