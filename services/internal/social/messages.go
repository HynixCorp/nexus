package social

import (
	"context"
	"strings"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

const evidencePrefix = "social:dm:"

func (s *Service) SendSocialMessage(ctx context.Context, req *connect.Request[v1.SendSocialMessageRequest]) (*connect.Response[v1.SendSocialMessageResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	text := strings.TrimSpace(req.Msg.Text)
	if err := s.checkChat(ctx, actor, text); err != nil {
		return nil, err
	}
	var target *v1.PlayerRef
	if req.Msg.Target != "" {
		target, err = s.target(ctx, req.Msg.Target)
		if err != nil {
			return nil, err
		}
	}
	result := &v1.SendSocialMessageResponse{}
	err = s.update(ctx, func(tx transaction) error {
		now := s.now()
		if target == nil {
			reply, found, err := tx.get(key{"reply", actor.Uuid, ""})
			if err != nil {
				return err
			}
			if !found || !reply.expires.After(now) {
				return missing("no recent conversation")
			}
			peer, err := decodeRecords[*v1.PlayerRef]([]record{reply})
			if err != nil {
				return err
			}
			target = peer[0]
		}
		a, b := actor.Uuid, target.Uuid
		if a == b {
			return invalid("choose another player")
		}
		location := s.deps.Directory.Location(b)
		if location == nil {
			return precondition("this player is unavailable")
		}
		target = location.Player
		if err := allowDM(tx, a, b); err != nil {
			return err
		}
		if err := allowRate(tx, a, "messages", now, s.cfg.MessageWindow, s.cfg.MessageLimit); err != nil {
			return err
		}
		event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_PRIVATE_MESSAGE, actor, b)
		// Proxies get their sender echo from the RPC result, including its evidence
		// reference. The recipient gets the event regardless of the sender's client.
		event.Text, event.Peer, event.EvidenceRef = text, target, evidencePrefix+event.Id
		expires := now.Add(s.cfg.EvidenceRetention)
		if err := save(tx, key{"evidence", "", event.Id}, event, expires); err != nil {
			return err
		}
		if err := save(tx, key{"reply", a, ""}, target, expires); err != nil {
			return err
		}
		if err := save(tx, key{"reply", b, ""}, actor, expires); err != nil {
			return err
		}
		result.Recipient, result.EvidenceRef = target, event.EvidenceRef
		return s.addEvent(tx, event)
	})
	return connect.NewResponse(result), err
}

func allowDM(tx transaction, a, b string) error {
	for _, pair := range [][2]string{{a, b}, {b, a}} {
		settings, err := readSettings(tx, pair[0])
		if err != nil {
			return err
		}
		switch settings.PrivateMessages {
		case v1.SocialPrivacy_SOCIAL_PRIVACY_NOBODY:
			return denied("private messages are unavailable")
		case v1.SocialPrivacy_SOCIAL_PRIVACY_FRIENDS:
			if _, friend, err := tx.get(key{"friend", pair[0], pair[1]}); err != nil || !friend {
				if err != nil {
					return err
				}
				return denied("private messages are unavailable")
			}
		}
	}
	prohibited, err := blocked(tx, a, b)
	if err != nil {
		return err
	}
	if prohibited {
		return denied("private messages are unavailable")
	}
	return nil
}

func (s *Service) GetSocialEvidence(ctx context.Context, req *connect.Request[v1.GetSocialEvidenceRequest]) (*connect.Response[v1.GetSocialEvidenceResponse], error) {
	claims := identity(ctx)
	if claims.Role != "admin" && claims.Role != "moderator" {
		return nil, denied("a direct staff credential is required")
	}
	raw, ok := strings.CutPrefix(req.Msg.EvidenceRef, evidencePrefix)
	id, err := playerID(raw)
	if !ok || err != nil {
		return nil, invalid("invalid social evidence reference")
	}
	result := &v1.GetSocialEvidenceResponse{}
	err = s.store.read(ctx, func(tx transaction) error {
		k := key{"evidence", "", id}
		row, found, err := tx.get(k)
		if err != nil {
			return err
		}
		if !found || !row.expires.After(s.now()) {
			return missing("evidence was not found")
		}
		values, err := decodeRecords[*v1.SocialEvent]([]record{row})
		if err == nil {
			result.Message = values[0]
		}
		return err
	})
	if err == nil {
		s.log.InfoContext(ctx, "social evidence read", "actor", claims.Subject, "reference", req.Msg.EvidenceRef)
	}
	return connect.NewResponse(result), err
}
