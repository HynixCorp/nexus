package economy

import (
	"context"
	"crypto/ed25519"
	"errors"
	"log/slog"
	"net/http"
	"slices"
	"strings"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
)

// WorkloadGuard validates a current backing CR and checks player presence.
type WorkloadGuard interface {
	CurrentWorkload(context.Context, platform.Claims) bool
	GameReadWorkload(context.Context, platform.Claims) (game, group string, allowed bool)
	PlayerOnWorkload(platform.Claims, string) bool
}

type economyIdentity struct{}
type economyReadAdmin struct{}

// PlayerRoles reads current network roles for the verified web account.
type PlayerRoles func(context.Context, string) ([]string, error)

type rpc struct {
	*nexusv1connect.UnimplementedEconomyServiceHandler
	*Service
}

type playerRequest interface{ GetPlayerUuid() string }

// Handler constructs the EconomyService Connect routes. Pass a role reader to authorize web admin reads.
func (s *Service) Handler(key ed25519.PublicKey, guard WorkloadGuard, log *slog.Logger, readers ...PlayerRoles) (string, http.Handler) {
	if log == nil {
		log = slog.Default()
	}
	var roles PlayerRoles
	if len(readers) > 0 {
		roles = readers[0]
	}
	auth := connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
		return func(ctx context.Context, req connect.AnyRequest) (connect.AnyResponse, error) {
			procedure := req.Spec().Procedure
			token := strings.Fields(req.Header().Get("Authorization"))
			var claims platform.Claims
			switch {
			case req.Header().Get("Authorization") != "":
				if len(token) != 2 || !strings.EqualFold(token[0], "Bearer") {
					return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("expected a bearer token"))
				}
				var err error
				claims, err = platform.VerifyToken(key, token[1], s.now())
				if err != nil {
					return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("invalid bearer token"))
				}
				if claims.ServerUID != "" && (guard == nil || !guard.CurrentWorkload(ctx, claims)) {
					return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("service credential has no active MinecraftServer"))
				}
			case webauth.Session(ctx) != nil:
				player := webauth.Session(ctx).GetPlayer().GetUuid()
				claims = platform.Claims{Role: "player", Subject: "player:" + player}
			case procedure != nexusv1connect.EconomyServiceListCatalogProcedure:
				return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("sign in or provide a bearer token"))
			}
			ctx, cancel := context.WithTimeout(ctx, 25*time.Second)
			defer cancel()
			browser := webauth.Session(ctx).GetPlayer().GetUuid()
			if browser != "" && roles != nil && claims.Role == "player" && needsEconomyReadAdmin(procedure, req.Any(), browser) {
				current, err := roles(ctx, browser)
				if err != nil {
					return nil, rpcFailure(ctx, log, err)
				}
				if slices.Contains(current, "admin") || slices.Contains(current, "owner") {
					ctx = context.WithValue(ctx, economyReadAdmin{}, true)
				}
			}
			if err := authorize(ctx, guard, claims, procedure, req.Any()); err != nil {
				return nil, err
			}
			response, err := next(context.WithValue(ctx, economyIdentity{}, claims), req)
			if err != nil {
				err = rpcFailure(ctx, log, err)
			}
			catalog, _ := req.Any().(*v1.ListCatalogRequest)
			if err == nil && (procedure == nexusv1connect.EconomyServiceGetCreatorPayoutsProcedure ||
				procedure == nexusv1connect.EconomyServiceListEconomyPurchasesProcedure || catalog.GetIncludeUnavailable()) {
				response.Header().Set("Cache-Control", "no-store")
			}
			return response, err
		}
	})
	return nexusv1connect.NewEconomyServiceHandler(&rpc{Service: s}, connect.WithInterceptors(auth), connect.WithReadMaxBytes(1<<20))
}

func needsEconomyReadAdmin(procedure string, message any, browser string) bool {
	if procedure == nexusv1connect.EconomyServiceGetCreatorPayoutsProcedure {
		return true
	}
	if request, ok := message.(*v1.ListEconomyPurchasesRequest); ok {
		target := normalizeUUID(request.PlayerUuid)
		return target != "" && target != browser
	}
	if request, ok := message.(*v1.ListCatalogRequest); ok {
		return request.IncludeUnavailable
	}
	return false
}

func canReadEconomyAdmin(ctx context.Context) bool {
	allowed, _ := ctx.Value(economyReadAdmin{}).(bool)
	return allowed
}

func authorize(ctx context.Context, guard WorkloadGuard, claims platform.Claims, procedure string, message any) error {
	denied := connect.NewError(connect.CodePermissionDenied, errors.New("role cannot access this economy operation"))
	switch procedure {
	case nexusv1connect.EconomyServiceListCatalogProcedure:
		if !message.(*v1.ListCatalogRequest).IncludeUnavailable ||
			claims.Role == "admin" && claims.ServerUID == "" || canReadEconomyAdmin(ctx) {
			return nil
		}
		return denied
	case nexusv1connect.EconomyServiceGetCreatorPayoutsProcedure:
		if claims.Role == "admin" || canReadEconomyAdmin(ctx) {
			return nil
		}
		return denied
	case nexusv1connect.EconomyServiceGrantEconomyItemProcedure, nexusv1connect.EconomyServiceRevokeEconomyItemProcedure,
		nexusv1connect.EconomyServiceAdjustEconomyBalanceProcedure:
		if claims.Role == "admin" && claims.ServerUID == "" {
			return nil
		}
		return denied
	}
	switch claims.Role {
	case "player", "proxy", "admin":
		return nil
	case "lobby":
		if claims.ServerUID == "" {
			return nil
		}
		return authorizeWorkloadPlayer(guard, claims, message, denied)
	case "server":
		switch procedure {
		case nexusv1connect.EconomyServiceGetWalletProcedure, nexusv1connect.EconomyServiceGetInventoryProcedure,
			nexusv1connect.EconomyServiceGetLoadoutProcedure, nexusv1connect.EconomyServiceGetEntitlementsProcedure:
			if guard != nil && claims.ServerUID != "" {
				if _, _, allowed := guard.GameReadWorkload(ctx, claims); allowed {
					return authorizeWorkloadPlayer(guard, claims, message, denied)
				}
			}
		}
	}
	return denied
}

func authorizeWorkloadPlayer(guard WorkloadGuard, claims platform.Claims, message any, denied error) error {
	request, ok := message.(playerRequest)
	if !ok {
		return denied
	}
	id := normalizeUUID(request.GetPlayerUuid())
	if id == "" {
		return connect.NewError(connect.CodeInvalidArgument, errInvalid)
	}
	if guard == nil || !guard.PlayerOnWorkload(claims, id) {
		return denied
	}
	return nil
}

func rpcFailure(ctx context.Context, log *slog.Logger, err error) error {
	code := connect.CodeInternal
	switch {
	case errors.Is(err, errInvalid):
		code = connect.CodeInvalidArgument
	case errors.Is(err, errMissing):
		code = connect.CodeNotFound
	case errors.Is(err, errConflict), errors.Is(err, errAlreadyOwned):
		code = connect.CodeAlreadyExists
	case errors.Is(err, errFunds), errors.Is(err, errRequirements), errors.Is(err, errUnavailable), errors.Is(err, errStaleQuote):
		code = connect.CodeFailedPrecondition
	case errors.Is(err, errLimit):
		code = connect.CodeResourceExhausted
	case errors.Is(err, errDisabled):
		code = connect.CodeUnavailable
	case errors.Is(err, context.Canceled):
		code = connect.CodeCanceled
	case errors.Is(err, context.DeadlineExceeded):
		code = connect.CodeDeadlineExceeded
	default:
		var rpcErr *connect.Error
		if errors.As(err, &rpcErr) {
			return rpcErr
		}
		log.ErrorContext(ctx, "economy operation failed", "error", err)
		err = errors.New("economy operation failed")
	}
	return connect.NewError(code, err)
}

func identity(ctx context.Context) platform.Claims {
	claims, _ := ctx.Value(economyIdentity{}).(platform.Claims)
	return claims
}

func player(ctx context.Context, req playerRequest) (string, error) {
	raw := req.GetPlayerUuid()
	id := normalizeUUID(raw)
	if claims := identity(ctx); claims.Role == "player" {
		if _, purchaseHistory := req.(*v1.ListEconomyPurchasesRequest); purchaseHistory && canReadEconomyAdmin(ctx) && id != "" {
			return id, nil
		}
		session := strings.TrimPrefix(claims.Subject, "player:")
		if raw == "" || id == session {
			return session, nil
		}
		return "", connect.NewError(connect.CodePermissionDenied, errors.New("use your own player UUID"))
	}
	if id == "" {
		return "", errInvalid
	}
	return id, nil
}

func (s *rpc) ListCatalog(ctx context.Context, req *connect.Request[v1.ListCatalogRequest]) (*connect.Response[v1.ListCatalogResponse], error) {
	now := s.now()
	var windows map[string]bool
	if !req.Msg.IncludeUnavailable {
		var err error
		windows, err = s.seasonalAvailability(ctx, now)
		if err != nil {
			return nil, err
		}
	}
	out := &v1.ListCatalogResponse{CheckoutEnabled: s.checkout != nil && len(s.config.StripePrices) > 0}
	for _, p := range s.config.products {
		if req.Msg.IncludeUnavailable || available(p, now) && seasonallyOpen(windows, p.Id) {
			out.Products = append(out.Products, proto.CloneOf(p))
		}
	}
	return connect.NewResponse(out), nil
}

func readPlayer[T any](ctx context.Context, s *Service, request playerRequest, build func(string, *account) *T) (*connect.Response[T], error) {
	id, err := player(ctx, request)
	if err != nil {
		return nil, err
	}
	a, err := s.store.read(ctx, id)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(build(id, a)), nil
}

func (s *rpc) GetWallet(ctx context.Context, req *connect.Request[v1.GetWalletRequest]) (*connect.Response[v1.GetWalletResponse], error) {
	return readPlayer(ctx, s.Service, req.Msg, func(id string, a *account) *v1.GetWalletResponse {
		w := s.wallet(id, a)
		if identity(ctx).Role == "server" {
			w.CreatorCode = ""
		}
		return &v1.GetWalletResponse{Wallet: w}
	})
}

func (s *rpc) GetInventory(ctx context.Context, req *connect.Request[v1.GetInventoryRequest]) (*connect.Response[v1.GetInventoryResponse], error) {
	return readPlayer(ctx, s.Service, req.Msg, func(_ string, a *account) *v1.GetInventoryResponse {
		out := &v1.GetInventoryResponse{}
		for id, h := range a.Items {
			var first time.Time
			for _, at := range h.Sources {
				if first.IsZero() || at.Before(first) {
					first = at
				}
			}
			out.Items = append(out.Items, &v1.EconomyOwnedItem{ItemId: id, Slot: h.Slot, AcquiredAt: timestamppb.New(first)})
		}
		slices.SortFunc(out.Items, func(a, b *v1.EconomyOwnedItem) int { return strings.Compare(a.ItemId, b.ItemId) })
		return out
	})
}

func (s *rpc) GetLoadout(ctx context.Context, req *connect.Request[v1.GetLoadoutRequest]) (*connect.Response[v1.GetLoadoutResponse], error) {
	return readPlayer(ctx, s.Service, req.Msg, func(id string, a *account) *v1.GetLoadoutResponse {
		return &v1.GetLoadoutResponse{Loadout: s.loadout(id, a, s.now())}
	})
}

func (s *rpc) GetEntitlements(ctx context.Context, req *connect.Request[v1.GetEntitlementsRequest]) (*connect.Response[v1.GetEntitlementsResponse], error) {
	return readPlayer(ctx, s.Service, req.Msg, func(id string, a *account) *v1.GetEntitlementsResponse {
		return &v1.GetEntitlementsResponse{Entitlements: s.entitlements(id, a, s.now())}
	})
}

func (s *rpc) EquipItem(ctx context.Context, req *connect.Request[v1.EquipItemRequest]) (*connect.Response[v1.EquipItemResponse], error) {
	id, err := player(ctx, req.Msg)
	if err != nil {
		return nil, err
	}
	p := s.config.byID[req.Msg.ItemId]
	if p.GetKind() != cosmetic {
		return nil, errMissing
	}
	loadout, err := s.equip(ctx, id, p.Slot, p)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.EquipItemResponse{Loadout: loadout}), nil
}

func (s *rpc) UnequipItem(ctx context.Context, req *connect.Request[v1.UnequipItemRequest]) (*connect.Response[v1.UnequipItemResponse], error) {
	id, err := player(ctx, req.Msg)
	if err != nil {
		return nil, err
	}
	if !slices.Contains(slots, req.Msg.Slot) {
		return nil, errInvalid
	}
	loadout, err := s.equip(ctx, id, req.Msg.Slot, nil)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.UnequipItemResponse{Loadout: loadout}), nil
}

func (s *Service) equip(ctx context.Context, player, slot string, p *v1.EconomyProduct) (*v1.EconomyLoadout, error) {
	var loadout *v1.EconomyLoadout
	err := s.store.transact(ctx, []string{player}, func(tx transaction) error {
		a := tx.account(player)
		prev := a.Equipped[slot]
		now := s.now()
		if p == nil {
			delete(a.Equipped, slot)
		} else {
			if _, owns := a.Items[p.Id]; !owns || !s.requirements(a, p, now) {
				return errRequirements
			}
			a.Equipped[slot] = p.Id
		}
		loadout = s.loadout(player, a, now)
		if prev == a.Equipped[slot] {
			return nil
		}
		return tx.emit(LoadoutSubject, player)
	})
	return loadout, err
}

func (s *rpc) PurchaseProduct(ctx context.Context, req *connect.Request[v1.PurchaseProductRequest]) (*connect.Response[v1.PurchaseProductResponse], error) {
	id, err := player(ctx, req.Msg)
	if err != nil {
		return nil, err
	}
	product := req.Msg
	p, w, err := s.purchaseVirtual(ctx, virtualPurchase{
		Payer: id, Recipient: id, Product: product.ProductId, Key: product.IdempotencyKey,
		Currency: product.Currency, Expected: product.ExpectedProduct,
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.PurchaseProductResponse{Purchase: p, Wallet: w}), nil
}

func (s *rpc) GiftProduct(ctx context.Context, req *connect.Request[v1.GiftProductRequest]) (*connect.Response[v1.GiftProductResponse], error) {
	id, err := player(ctx, req.Msg)
	if err != nil {
		return nil, err
	}
	recipient := normalizeUUID(req.Msg.RecipientUuid)
	if recipient == "" || recipient == id {
		return nil, errInvalid
	}
	product := req.Msg
	p, w, err := s.purchaseVirtual(ctx, virtualPurchase{
		Payer: id, Recipient: recipient, Product: product.ProductId, Key: product.IdempotencyKey,
		Currency: product.Currency, Expected: product.ExpectedProduct,
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.GiftProductResponse{Purchase: p, Wallet: w}), nil
}

func (s *rpc) ListEconomyPurchases(ctx context.Context, req *connect.Request[v1.ListEconomyPurchasesRequest]) (*connect.Response[v1.ListEconomyPurchasesResponse], error) {
	id, err := player(ctx, req.Msg)
	if err != nil {
		return nil, err
	}
	limit, before := int(req.Msg.PageSize), req.Msg.PageToken
	if limit < 0 || limit > 100 || before != "" && !validUUID(before) {
		return nil, errInvalid
	}
	if limit == 0 {
		limit = 30
	}
	found, err := s.store.history(ctx, id, before, limit+1)
	if err != nil {
		return nil, err
	}
	out := &v1.ListEconomyPurchasesResponse{Purchases: found}
	if len(found) > limit {
		out.Purchases = found[:limit]
		out.NextPageToken = found[limit-1].Id
	}
	return connect.NewResponse(out), nil
}

func (s *rpc) SetCreatorCode(ctx context.Context, req *connect.Request[v1.SetCreatorCodeRequest]) (*connect.Response[v1.SetCreatorCodeResponse], error) {
	id, err := player(ctx, req.Msg)
	if err != nil {
		return nil, err
	}
	code := strings.ToLower(strings.TrimSpace(req.Msg.Code))
	if code != "" && s.config.Creators[code].PlayerUUID == "" {
		return nil, errMissing
	}
	if s.config.Creators[code].PlayerUUID == id {
		return nil, errInvalid
	}
	err = s.store.transact(ctx, []string{id}, func(tx transaction) error {
		a := tx.account(id)
		if a.CreatorCode == code {
			return nil
		}
		a.CreatorCode = code
		return tx.emit(WalletSubject, id)
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.SetCreatorCodeResponse{Code: code}), nil
}

type adminChange struct {
	Actor, Player, Key, Reason, Item string
	Currency                         v1.EconomyCurrency
	Delta                            int64
	Revoke                           bool
}

func (s *rpc) GrantEconomyItem(ctx context.Context, req *connect.Request[v1.GrantEconomyItemRequest]) (*connect.Response[v1.GrantEconomyItemResponse], error) {
	msg := req.Msg
	_, err := s.admin(ctx, adminChange{Player: normalizeUUID(msg.PlayerUuid), Key: msg.IdempotencyKey, Reason: msg.Reason, Item: msg.ItemId})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.GrantEconomyItemResponse{}), nil
}

func (s *rpc) RevokeEconomyItem(ctx context.Context, req *connect.Request[v1.RevokeEconomyItemRequest]) (*connect.Response[v1.RevokeEconomyItemResponse], error) {
	msg := req.Msg
	_, err := s.admin(ctx, adminChange{Player: normalizeUUID(msg.PlayerUuid), Key: msg.IdempotencyKey, Reason: msg.Reason, Item: msg.ItemId, Revoke: true})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.RevokeEconomyItemResponse{}), nil
}

func (s *rpc) AdjustEconomyBalance(ctx context.Context, req *connect.Request[v1.AdjustEconomyBalanceRequest]) (*connect.Response[v1.AdjustEconomyBalanceResponse], error) {
	msg := req.Msg
	w, err := s.admin(ctx, adminChange{Player: normalizeUUID(msg.PlayerUuid), Key: msg.IdempotencyKey, Reason: msg.Reason, Currency: msg.Currency, Delta: msg.Delta})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.AdjustEconomyBalanceResponse{Wallet: w}), nil
}

func (s *Service) admin(ctx context.Context, req adminChange) (*v1.EconomyWallet, error) {
	req.Actor = identity(ctx).Subject
	if req.Player == "" || !validReason(req.Reason) || !keyPattern.MatchString(req.Key) ||
		req.Item == "" && (req.Delta == 0 || req.Delta < -maxAmount || req.Delta > maxAmount ||
			req.Currency != coins && req.Currency != gems) {
		return nil, errInvalid
	}
	var wallet *v1.EconomyWallet
	err := s.store.transact(ctx, []string{req.Player}, func(tx transaction) error {
		key := "admin:" + req.Key
		a := tx.account(req.Player)
		_, err := once(tx, req.Player, key, req, func() (struct{}, error) {
			now := s.now()
			e := journalEntry{Player: req.Player, Key: key, Actor: req.Actor, Reason: req.Reason, At: now}
			switch {
			case req.Revoke:
				if !idPattern.MatchString(req.Item) {
					return struct{}{}, errInvalid
				}
				removeItem(a, req.Item)
				e.Reason = "Revoke " + req.Item + ": " + e.Reason
			case req.Item != "":
				p := s.config.byID[req.Item]
				if p.GetKind() != cosmetic {
					return struct{}{}, errMissing
				}
				addItem(a, p, key, now)
				e.Reason = "Grant " + req.Item + ": " + e.Reason
			case req.Currency == coins:
				e.Coins = req.Delta
			case req.Currency == gems:
				e.Gems = req.Delta
			}
			if req.Item != "" {
				if err := tx.emit(LoadoutSubject, req.Player); err != nil {
					return struct{}{}, err
				}
			}
			return struct{}{}, s.changeBalance(tx, e)
		})
		wallet = s.wallet(req.Player, a)
		return err
	})
	return wallet, err
}

func (s *rpc) GetCreatorPayouts(ctx context.Context, req *connect.Request[v1.GetCreatorPayoutsRequest]) (*connect.Response[v1.GetCreatorPayoutsResponse], error) {
	from, until := req.Msg.From, req.Msg.Until
	code := strings.ToLower(strings.TrimSpace(req.Msg.CreatorCode))
	if !from.IsValid() || !until.IsValid() || !from.AsTime().Before(until.AsTime()) ||
		until.AsTime().Sub(from.AsTime()) > 366*24*time.Hour || code != "" && !idPattern.MatchString(code) {
		return nil, errInvalid
	}
	report, err := s.store.payouts(ctx, from.AsTime(), until.AsTime(), code)
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.GetCreatorPayoutsResponse{Payouts: report}), nil
}
