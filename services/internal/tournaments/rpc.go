package tournaments

import (
	"context"
	"crypto/ed25519"
	"log/slog"
	"net/http"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/roles"
	"github.com/HynixCorp/nexus/services/internal/webauth"
)

type rpc struct{ *Service }
type identityKey struct{}
type identity struct {
	player   string
	operator bool
	subject  string
}
type playerRequest interface{ GetPlayerUuid() string }

// Handler mounts public bracket and calendar reads and authenticated mutations.
func (s *Service) Handler(key ed25519.PublicKey, log *slog.Logger) (string, http.Handler) {
	auth := connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			if message, write := req.Any().(playerRequest); write {
				caller, err := s.authenticate(ctx, req.Header().Get("Authorization"), message.GetPlayerUuid(), key)
				if err != nil {
					return nil, err
				}
				ctx = context.WithValue(ctx, identityKey{}, caller)
			}
			value, err := next(ctx, req)
			if err != nil && connect.CodeOf(err) == connect.CodeUnknown {
				log.ErrorContext(ctx, "tournament request failed", "error", err)
				err = errRPC(connect.CodeUnavailable, "the tournament service is temporarily unavailable")
			}
			return value, err
		}
	})
	return nexusv1connect.NewTournamentServiceHandler(rpc{s}, connect.WithInterceptors(auth), connect.WithReadMaxBytes(64<<10))
}

func (s *Service) authenticate(ctx context.Context, authorization, actor string, key ed25519.PublicKey) (identity, error) {
	if authorization == "" {
		if id := playerID(webauth.Session(ctx).GetPlayer().GetUuid()); id != "" {
			return identity{player: id}, nil
		}
	}
	token := strings.Fields(authorization)
	if len(token) != 2 || !strings.EqualFold(token[0], "Bearer") {
		return identity{}, errRPC(connect.CodeUnauthenticated, "sign in to continue")
	}
	claims, err := platform.VerifyToken(key, token[1], s.now())
	if err != nil {
		return identity{}, errRPC(connect.CodeUnauthenticated, "invalid bearer credential")
	}
	id := playerID(actor)
	switch claims.Role {
	case "admin":
		if claims.ServerUID == "" {
			return identity{player: id, operator: true, subject: claims.Subject}, nil
		}
	case "lobby":
		if id != "" && (claims.ServerUID == "" || s.deps.ValidateLobby != nil && s.deps.ValidateLobby(ctx, claims) &&
			s.deps.OnLobby != nil && s.deps.OnLobby(claims, id)) {
			return identity{player: id}, nil
		}
	}
	return identity{}, errRPC(connect.CodePermissionDenied, "this credential cannot perform tournament operations")
}

func caller(ctx context.Context) identity {
	current, _ := ctx.Value(identityKey{}).(identity)
	return current
}

func (s *Service) hostAccess(ctx context.Context) (staff, host bool, err error) {
	id := caller(ctx)
	if id.operator {
		return true, true, nil
	}
	if id.player == "" || s.deps.Roles == nil {
		return false, false, nil
	}
	current, err := s.deps.Roles(ctx, id.player)
	if err != nil {
		return false, false, err
	}
	staff = roles.RankOf(current) >= roles.RankOf([]string{"moderator"})
	return staff, staff || slices.Contains(current, "host"), nil
}

func (r rpc) ListTournaments(ctx context.Context, req *connect.Request[v1.ListTournamentsRequest]) (*connect.Response[v1.ListTournamentsResponse], error) {
	token := req.Msg.PageToken
	if token != "" && !validID(token) {
		return nil, errRPC(connect.CodeInvalidArgument, "invalid page token")
	}
	keys, err := r.db.list(ctx, cupPrefix, cupPrefix+token, pageSize+1)
	if err != nil {
		return nil, err
	}
	out := &v1.ListTournamentsResponse{}
	for _, key := range keys[:min(pageSize, len(keys))] {
		c, err := read[cup](ctx, r.db, key)
		if err != nil {
			return nil, err
		}
		t := c.Tournament
		t.Status, t.Matches, t.Entries = phase(t, r.now()), nil, nil
		out.Tournaments = append(out.Tournaments, t)
	}
	if len(keys) > pageSize {
		out.NextPageToken = strings.TrimPrefix(keys[pageSize-1], cupPrefix)
	}
	return connect.NewResponse(out), nil
}

func (r rpc) GetTournament(ctx context.Context, req *connect.Request[v1.GetTournamentRequest]) (*connect.Response[v1.GetTournamentResponse], error) {
	c, err := r.readCup(ctx, req.Msg.TournamentId)
	if err != nil {
		return nil, err
	}
	c.Tournament.Status = phase(c.Tournament, r.now())
	return connect.NewResponse(&v1.GetTournamentResponse{Tournament: c.Tournament}), nil
}

func (r rpc) CreateTournament(ctx context.Context, req *connect.Request[v1.CreateTournamentRequest]) (*connect.Response[v1.CreateTournamentResponse], error) {
	msg := req.Msg
	staff, host, err := r.hostAccess(ctx)
	if err != nil {
		return nil, err
	}
	if !host && r.deps.Supporter != nil {
		rank, err := r.deps.Supporter(ctx, caller(ctx).player)
		if err != nil {
			return nil, err
		}
		host = rank != ""
	}
	if !host {
		return nil, errRPC(connect.CodePermissionDenied, "a supporter or host entitlement is required")
	}
	if !validID(msg.TournamentId) || !r.validRules(msg.Rules, staff) {
		return nil, errRPC(connect.CodeInvalidArgument, "invalid tournament rules")
	}
	t := &v1.Tournament{Id: msg.TournamentId, Rules: msg.Rules}
	t.Status = phase(t, r.now())
	err = edit(ctx, r.db, cupPrefix+t.Id, func(c *cup, found bool) error {
		if found {
			return errRPC(connect.CodeAlreadyExists, "this tournament ID is already in use")
		}
		*c = cup{Tournament: t, Host: caller(ctx).player, Games: make(map[string]*series)}
		return nil
	})
	return connect.NewResponse(&v1.CreateTournamentResponse{Tournament: t}), err
}

func (r rpc) EnterTournament(ctx context.Context, req *connect.Request[v1.EnterTournamentRequest]) (*connect.Response[v1.EnterTournamentResponse], error) {
	id := caller(ctx).player
	if id == "" {
		return nil, errRPC(connect.CodeInvalidArgument, "a player is required")
	}
	entry, err := r.enter(ctx, req.Msg.TournamentId, id, req.Msg.Party)
	return connect.NewResponse(&v1.EnterTournamentResponse{Entry: entry}), err
}

func (r rpc) CheckInTournament(ctx context.Context, req *connect.Request[v1.CheckInTournamentRequest]) (*connect.Response[v1.CheckInTournamentResponse], error) {
	entry, err := r.checkIn(ctx, req.Msg.TournamentId, caller(ctx).player)
	return connect.NewResponse(&v1.CheckInTournamentResponse{Entry: entry}), err
}

func (r rpc) JoinTournamentMatch(ctx context.Context, req *connect.Request[v1.JoinTournamentMatchRequest]) (*connect.Response[v1.JoinTournamentMatchResponse], error) {
	msg, id := req.Msg, caller(ctx).player
	if id == "" {
		return nil, errRPC(connect.CodeInvalidArgument, "a player is required")
	}
	c, err := r.readCup(ctx, msg.TournamentId)
	if err != nil {
		return nil, err
	}
	m, g := c.match(msg.MatchId), c.Games[msg.MatchId]
	if m == nil {
		return nil, missingMatch()
	}
	if m.Status != ready {
		return nil, errRPC(connect.CodeFailedPrecondition, "the match is not ready")
	}
	a, b := c.roster(m)
	for i, team := range [][]*v1.PlayerRef{a, b} {
		for _, player := range team {
			if player.Uuid == id {
				return connect.NewResponse(&v1.JoinTournamentMatchResponse{}), r.assign(ctx, c, m, g, i, team, []*v1.PlayerRef{player}, true)
			}
		}
	}
	if !msg.Spectate || !c.Tournament.Rules.Featured || !g.Arrived.IsZero() && g.Arrived.Add(r.config.GameTimeout).Before(r.now()) {
		return nil, errRPC(connect.CodePermissionDenied, "this match is private")
	}
	if err := r.deps.AdmitSpectator(ctx, g.Server, id); err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.JoinTournamentMatchResponse{}), r.assign(ctx, c, m, g, 0, nil, []*v1.PlayerRef{{Uuid: id}}, true)
}

func (r rpc) DisputeTournamentMatch(ctx context.Context, req *connect.Request[v1.DisputeTournamentMatchRequest]) (*connect.Response[v1.DisputeTournamentMatchResponse], error) {
	msg, id := req.Msg, caller(ctx).player
	if !validText(msg.Reason, 300) {
		return nil, errRPC(connect.CodeInvalidArgument, "a short dispute reason is required")
	}
	err := r.editCup(ctx, msg.TournamentId, func(c *cup) error {
		m, g := c.match(msg.MatchId), c.Games[msg.MatchId]
		if m == nil {
			return missingMatch()
		}
		if !slices.Contains(c.playerIDs(m), id) {
			return errRPC(connect.CodePermissionDenied, "only competitors can dispute the match")
		}
		if m.Status == disputed && g.DisputedBy == id && g.DisputeReason == msg.Reason {
			return nil
		}
		if m.Status != finished || !g.ReviewUntil.After(r.now()) {
			return errRPC(connect.CodeFailedPrecondition, "the dispute window is closed")
		}
		m.Status, m.ReviewUntil = disputed, nil
		g.DisputedBy, g.DisputeReason = id, msg.Reason
		return nil
	})
	return connect.NewResponse(&v1.DisputeTournamentMatchResponse{}), err
}

func (r rpc) GetTournamentDispute(ctx context.Context, req *connect.Request[v1.GetTournamentDisputeRequest]) (*connect.Response[v1.GetTournamentDisputeResponse], error) {
	staff, _, err := r.hostAccess(ctx)
	if err != nil {
		return nil, err
	}
	if !staff {
		return nil, errRPC(connect.CodePermissionDenied, "staff access is required")
	}
	c, err := r.readCup(ctx, req.Msg.TournamentId)
	if err != nil {
		return nil, err
	}
	match, state := c.match(req.Msg.MatchId), c.Games[req.Msg.MatchId]
	if match == nil || state.DisputeReason == "" {
		return nil, errRPC(connect.CodeNotFound, "dispute not found")
	}
	return connect.NewResponse(&v1.GetTournamentDisputeResponse{Match: match, ReportedBy: state.DisputedBy,
		Reason: state.DisputeReason, ResolvedBy: state.ResolvedBy, ResolutionReason: state.ResolutionReason}), nil
}

func (r rpc) ResolveTournamentMatch(ctx context.Context, req *connect.Request[v1.ResolveTournamentMatchRequest]) (*connect.Response[v1.ResolveTournamentMatchResponse], error) {
	staff, _, err := r.hostAccess(ctx)
	if err != nil {
		return nil, err
	}
	if !staff {
		return nil, errRPC(connect.CodePermissionDenied, "staff access is required")
	}
	msg := req.Msg
	if !validText(msg.Reason, 300) {
		return nil, errRPC(connect.CodeInvalidArgument, "a short ruling reason is required")
	}
	var match *v1.TournamentMatch
	err = r.editCup(ctx, msg.TournamentId, func(c *cup) error {
		match = c.match(msg.MatchId)
		if match == nil {
			return missingMatch()
		}
		g := c.Games[match.Id]
		if match.Status == finished && g.ResolutionReason == msg.Reason && match.WinnerEntryId == msg.WinnerEntryId {
			return nil
		}
		if match.Status != disputed {
			return errRPC(connect.CodeFailedPrecondition, "the match is not disputed")
		}
		winner := msg.WinnerEntryId
		if winner != "" && winner != match.FirstEntryId && winner != match.SecondEntryId {
			return errRPC(connect.CodeInvalidArgument, "the winner must be a match entry")
		}
		id := caller(ctx)
		g.ResolvedBy, g.ResolutionReason = id.player, msg.Reason
		if g.ResolvedBy == "" {
			g.ResolvedBy = id.subject
		}
		c.closeSeries(match, winner, "staff", time.Time{})
		c.advance(r.now())
		return nil
	})
	return connect.NewResponse(&v1.ResolveTournamentMatchResponse{Match: match}), err
}
