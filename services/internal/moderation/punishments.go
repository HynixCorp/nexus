package moderation

import (
	"context"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func (s *service) IssuePunishment(ctx context.Context, req *connect.Request[v1.IssuePunishmentRequest]) (*connect.Response[v1.IssuePunishmentResponse], error) {
	r := req.Msg
	player, err := parseID(r.PlayerUuid)
	if err != nil {
		return nil, err
	}
	if r.Kind < v1.PunishmentKind_PUNISHMENT_KIND_BAN || r.Kind > v1.PunishmentKind_PUNISHMENT_KIND_WARN {
		return nil, invalid("invalid punishment kind")
	}
	if r.ServerId != "" && !serverPattern.MatchString(r.ServerId) {
		return nil, invalid("invalid server ID")
	}
	if !validateText(r.Reason, 1024, true) || !validateText(r.Evidence, 4096, false) {
		return nil, invalid("a reason of at most 1024 bytes and evidence of at most 4096 bytes are required")
	}
	if r.IpHash != "" && (!ban(r.Kind) || !hashPattern.MatchString(r.IpHash)) {
		return nil, invalid("an IP digest is only accepted for a ban")
	}

	now := s.now().UTC()
	var expires *timestamppb.Timestamp
	switch r.Kind {
	case v1.PunishmentKind_PUNISHMENT_KIND_TEMPBAN, v1.PunishmentKind_PUNISHMENT_KIND_TEMPMUTE:
		if r.Duration == nil || r.Duration.CheckValid() != nil || r.Duration.AsDuration() < time.Second || r.Duration.AsDuration() > 3650*24*time.Hour {
			return nil, invalid("a temporary punishment requires a duration from 1 second to 10 years")
		}
		expires = timestamppb.New(now.Add(r.Duration.AsDuration()))
	default:
		if r.Duration != nil {
			return nil, invalid("this punishment kind does not take a duration")
		}
	}
	issuer, err := s.actorRank(ctx)
	if err != nil {
		return nil, err
	}
	target, err := s.playerRank(ctx, player)
	if err != nil {
		return nil, err
	}
	if err := outranked(issuer, target); err != nil {
		return nil, err
	}

	id, err := uuid.NewV7()
	if err != nil {
		return nil, err
	}
	p := &v1.Punishment{
		Id: id.String(), PlayerUuid: player, Kind: r.Kind, ServerId: r.ServerId, Reason: r.Reason, Evidence: r.Evidence,
		IssuedBy: caller(ctx).actor, IssuedAt: timestamppb.New(now), ExpiresAt: expires, MatchesIp: r.IpHash != "",
	}
	err = s.mutate(ctx, now, func(tx Transaction) error {
		if err := tx.InsertPunishment(ctx, p, r.IpHash, issuer); err != nil {
			return err
		}
		return emitPunishment(ctx, tx, p)
	})
	return connect.NewResponse(&v1.IssuePunishmentResponse{Punishment: p}), err
}

func (s *service) RevokePunishment(ctx context.Context, req *connect.Request[v1.RevokePunishmentRequest]) (*connect.Response[v1.RevokePunishmentResponse], error) {
	r := req.Msg
	if !validateText(r.Reason, 1024, true) {
		return nil, invalid("a revocation reason of at most 1024 bytes is required")
	}
	sel := Selection{Kind: r.Kind, Server: r.ServerId}
	var err error
	if r.PunishmentId != "" {
		if r.PlayerUuid != "" || r.Kind != 0 || r.ServerId != "" {
			return nil, invalid("select either a punishment ID or a player, kind and scope")
		}
		sel.ID, err = parseID(r.PunishmentId)
	} else {
		if !ban(r.Kind) && !mute(r.Kind) || r.ServerId != "" && !serverPattern.MatchString(r.ServerId) {
			return nil, invalid("revocation by player requires a ban or mute kind and valid scope")
		}
		sel.Player, err = parseID(r.PlayerUuid)
	}
	if err != nil {
		return nil, err
	}

	now := s.now().UTC()
	issuer, err := s.actorRank(ctx)
	if err != nil {
		return nil, err
	}
	var changes []*v1.Punishment
	err = s.mutate(ctx, now, func(tx Transaction) error {
		rows, err := tx.Revoke(ctx, sel, caller(ctx).actor, r.Reason, now, issuer)
		if err != nil {
			return err
		}
		changes = rows
		for _, p := range changes {
			if err := emitPunishment(ctx, tx, p); err != nil {
				return err
			}
		}
		return nil
	})
	return connect.NewResponse(&v1.RevokePunishmentResponse{Punishments: changes}), err
}

func (s *service) GetActivePunishments(ctx context.Context, req *connect.Request[v1.GetActivePunishmentsRequest]) (*connect.Response[v1.GetActivePunishmentsResponse], error) {
	r := req.Msg
	claims := caller(ctx).claims
	scope, err := serverScope(claims, r.ServerId)
	if err != nil {
		return nil, err
	}
	var player string
	if r.PlayerUuid != "" {
		player, err = parseID(r.PlayerUuid)
		if err != nil {
			return nil, err
		}
	}
	if player == "" && r.IpHash == "" {
		return nil, invalid("a player UUID or an IP digest is required")
	}
	if r.IpHash != "" {
		if backend(claims) {
			return nil, rpcError(connect.CodePermissionDenied, "this service role cannot query IP digests")
		}
		if !hashPattern.MatchString(r.IpHash) {
			return nil, invalid("invalid IP digest")
		}
	}
	now := s.now().UTC()
	if r.ObserveIp {
		if claims.Role != "proxy" {
			return nil, rpcError(connect.CodePermissionDenied, "only a proxy can record sightings")
		}
		if player == "" || r.IpHash == "" {
			return nil, invalid("a sighting requires a player UUID and an IP digest")
		}
		if err := s.store.ObserveIP(ctx, player, r.IpHash, now); err != nil {
			return nil, err
		}
	}
	found, err := s.store.Active(ctx, player, r.IpHash, scope, now)
	if err != nil {
		return nil, err
	}
	var applicable []*v1.Punishment
	var target rank
	var ranked bool
	for _, match := range found {
		if player != "" && match.PlayerUuid != player {
			// Only collateral IP matches depend on the connecting player's current rank.
			if !ranked {
				target, err = s.playerRank(ctx, player)
				if err != nil {
					return nil, err
				}
				ranked = true
			}
			if target >= match.issuer {
				continue
			}
		}
		p := match.Punishment
		if !staff(claims) {
			p = notice(p)
		}
		applicable = append(applicable, p)
	}
	return connect.NewResponse(&v1.GetActivePunishmentsResponse{Punishments: applicable}), nil
}

func (s *service) History(ctx context.Context, req *connect.Request[v1.HistoryRequest]) (*connect.Response[v1.HistoryResponse], error) {
	player, err := parseID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	page, err := pageOptions(req.Msg.PageToken, req.Msg.PageSize)
	if err != nil {
		return nil, err
	}
	found, err := s.store.History(ctx, player, page)
	if err != nil {
		return nil, err
	}
	found, token := nextPage(found, page)
	return connect.NewResponse(&v1.HistoryResponse{Punishments: found, NextPageToken: token}), nil
}

func (s *service) FindAlts(ctx context.Context, req *connect.Request[v1.FindAltsRequest]) (*connect.Response[v1.FindAltsResponse], error) {
	player, err := parseID(req.Msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	found, err := s.store.Alts(ctx, player, s.now().Add(-observationAge), maxAlts+1)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.FindAltsResponse{PlayerUuids: found[:min(len(found), maxAlts)], Truncated: len(found) > maxAlts}), nil
}
