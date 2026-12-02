package social

import (
	"context"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
)

func (s *Service) GetFriends(ctx context.Context, req *connect.Request[v1.GetFriendsRequest]) (*connect.Response[v1.GetFriendsResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	reply := &v1.GetFriendsResponse{}
	var friends []*v1.PlayerRef
	err = s.store.read(ctx, func(tx transaction) error {
		reply.Settings, err = readSettings(tx, actor.Uuid)
		if err != nil {
			return err
		}
		for kind, dest := range map[string]*[]*v1.PlayerRef{
			"friend": &friends, "friend-in": &reply.Incoming, "friend-out": &reply.Outgoing, "block": &reply.Blocked,
		} {
			*dest, err = list[*v1.PlayerRef](tx, kind, actor.Uuid)
			if err != nil {
				return err
			}
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	// Fetch access and readiness once per backend. Friends often share a lobby.
	type access struct {
		game              string
		visible, joinable bool
	}
	servers := map[string]access{}
	for _, friend := range friends {
		location := s.deps.Directory.Location(friend.Uuid)
		item := &v1.SocialPlayer{Player: friend, Online: location != nil}
		if location != nil {
			item.Player = location.Player
			id := location.ServerId
			info, found := servers[id]
			if id != "" && !found {
				info.game, info.visible, info.joinable, err = s.deps.Directory.Server(ctx, id, []string{actor.Uuid})
				if err != nil {
					return nil, err
				}
				servers[id] = info
			}
			if info.visible {
				item.ServerId, item.GameType, item.Joinable = id, info.game, info.joinable
			}
		}
		reply.Friends = append(reply.Friends, item)
	}
	return connect.NewResponse(reply), nil
}

func (s *Service) ChangeFriend(ctx context.Context, req *connect.Request[v1.ChangeFriendRequest]) (*connect.Response[v1.ChangeFriendResponse], error) {
	actor, err := s.actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	target, err := s.target(ctx, req.Msg.Target)
	if err != nil {
		return nil, err
	}
	if actor.Uuid == target.Uuid {
		return nil, invalid("choose another player")
	}
	err = s.update(ctx, func(tx transaction) error {
		return s.changeFriend(ctx, tx, actor, target, req.Msg.Action)
	})
	return connect.NewResponse(&v1.ChangeFriendResponse{}), err
}

func (s *Service) changeFriend(ctx context.Context, tx transaction, actor, target *v1.PlayerRef, action v1.FriendAction) error {
	a, b := actor.Uuid, target.Uuid
	mine, theirs := key{"friend", a, b}, key{"friend", b, a}
	reqMine, reqTheirs := key{"friend-out", a, b}, key{"friend-in", b, a}
	incoming, otherOutgoing := key{"friend-in", a, b}, key{"friend-out", b, a}
	block := key{"block", a, b}
	now := s.now()
	switch action {
	case v1.FriendAction_FRIEND_ACTION_BLOCK:
		rows, err := tx.list("block", a)
		if err != nil {
			return err
		}
		if len(rows) >= s.cfg.MaxFriends {
			if _, exists, err := tx.get(block); err != nil || !exists {
				if err != nil {
					return err
				}
				return exhausted("block list is full")
			}
		}
		if err := removeRecords(tx, mine, theirs, reqMine, reqTheirs, incoming, otherOutgoing); err != nil {
			return err
		}
		return save(tx, block, target, time.Time{})
	case v1.FriendAction_FRIEND_ACTION_UNBLOCK:
		return tx.remove(block)
	case v1.FriendAction_FRIEND_ACTION_DENY:
		return removeRecords(tx, incoming, otherOutgoing)
	case v1.FriendAction_FRIEND_ACTION_REMOVE:
		return removeRecords(tx, mine, theirs, reqMine, reqTheirs, incoming, otherOutgoing)
	}
	if prohibited, err := blocked(tx, a, b); err != nil || prohibited {
		if err != nil {
			return err
		}
		return denied("this player is unavailable")
	}
	_, friends, err := tx.get(mine)
	if err != nil {
		return err
	}
	switch action {
	case v1.FriendAction_FRIEND_ACTION_REQUEST:
		settings, err := readSettings(tx, b)
		if err != nil {
			return err
		}
		if settings.FriendRequests != v1.SocialPrivacy_SOCIAL_PRIVACY_EVERYONE {
			return denied("this player is unavailable")
		}
		if _, requested, err := tx.get(reqMine); err != nil || requested || friends {
			return err
		}
		if _, requested, err := tx.get(incoming); err != nil || requested {
			if err != nil {
				return err
			}
			return precondition("this player has already sent you a request")
		}
		for k, owner := range map[string]string{"friend-out": a, "friend-in": b} {
			requests, err := tx.list(k, owner)
			if err != nil {
				return err
			}
			if len(requests) >= s.cfg.MaxFriends {
				return exhausted("friend request list is full")
			}
		}
		if err := allowRate(tx, a, "requests", now, rateWindow, s.cfg.RequestLimit); err != nil {
			return err
		}
		if err := save(tx, reqMine, target, time.Time{}); err != nil {
			return err
		}
		if err := save(tx, reqTheirs, actor, time.Time{}); err != nil {
			return err
		}
		return s.addEvent(tx, newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_FRIEND_REQUEST, actor, b))
	case v1.FriendAction_FRIEND_ACTION_ACCEPT:
		if friends {
			return nil
		}
		if _, requested, err := tx.get(incoming); err != nil || !requested {
			if err != nil {
				return err
			}
			return missing("friend request was not found")
		}
		for _, id := range []string{a, b} {
			friends, err := tx.list("friend", id)
			if err != nil {
				return err
			}
			if len(friends) >= s.cfg.MaxFriends {
				return exhausted("friend list is full")
			}
		}
		if err := save(tx, mine, target, time.Time{}); err != nil {
			return err
		}
		if err := save(tx, theirs, actor, time.Time{}); err != nil {
			return err
		}
		if err := removeRecords(tx, reqMine, reqTheirs, incoming, otherOutgoing); err != nil {
			return err
		}
		return s.addEvent(tx, newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_FRIEND_ACCEPTED, actor, b))
	case v1.FriendAction_FRIEND_ACTION_JOIN:
		if !friends {
			return denied("you must be friends to join this player")
		}
		if s.deps.Directory.Location(a) == nil {
			return precondition("join the network first")
		}
		id := s.deps.Directory.Location(b).GetServerId()
		if id == "" {
			return precondition("your friend is not on a joinable server")
		}
		_, _, joinable, err := s.deps.Directory.Server(ctx, id, []string{a})
		if err != nil {
			return err
		}
		if !joinable {
			return precondition("your friend is not on a joinable server")
		}
		event := newEvent(now, v1.SocialEventKind_SOCIAL_EVENT_KIND_JOIN_FRIEND, target, a)
		event.ServerId = id
		return s.addEvent(tx, event)
	default:
		return invalid("unknown friend action")
	}
}

func removeRecords(tx transaction, keys ...key) error {
	for _, k := range keys {
		if err := tx.remove(k); err != nil {
			return err
		}
	}
	return nil
}

func (s *Service) notifyPresence(ctx context.Context, player *v1.PlayerRef, online bool) error {
	return s.update(ctx, func(tx transaction) error {
		friends, err := list[*v1.PlayerRef](tx, "friend", player.Uuid)
		if err != nil {
			return err
		}
		var targets []string
		for _, friend := range friends {
			if s.deps.Directory.Location(friend.Uuid) == nil {
				continue
			}
			settings, err := readSettings(tx, friend.Uuid)
			if err != nil {
				return err
			}
			if settings.GetFriendNotifications() {
				targets = append(targets, friend.Uuid)
			}
		}
		kind := v1.SocialEventKind_SOCIAL_EVENT_KIND_FRIEND_OFFLINE
		if online {
			kind = v1.SocialEventKind_SOCIAL_EVENT_KIND_FRIEND_ONLINE
		}
		return s.addEvent(tx, newEvent(s.now(), kind, player, targets...))
	})
}
