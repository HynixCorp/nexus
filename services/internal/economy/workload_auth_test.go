package economy

import (
	"context"
	"crypto/ed25519"
	"net/http/httptest"
	"testing"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/proto"
)

type economyWorkloads struct{}

func (economyWorkloads) CurrentWorkload(_ context.Context, claims platform.Claims) bool {
	return claims.ServerUID == "current"
}

func (economyWorkloads) PlayerOnWorkload(claims platform.Claims, player string) bool {
	return player == alice || claims.Subject == "server:persistent"
}

func (economyWorkloads) GameReadWorkload(_ context.Context, claims platform.Claims) (string, string, bool) {
	return "duels", "fleet:duels", claims.Subject == "server:duels-game-reads"
}

func economyClient(t *testing.T, s *Service, claims ...platform.Claims) []nexusv1connect.EconomyServiceClient {
	t.Helper()
	public, private, err := ed25519.GenerateKey(nil)
	require.NoError(t, err)
	_, handler := s.Handler(public, economyWorkloads{}, nil)
	server := httptest.NewServer(handler)
	t.Cleanup(server.Close)
	clients := make([]nexusv1connect.EconomyServiceClient, 0, len(claims))
	for _, claim := range claims {
		token, err := platform.SignToken(private, claim)
		require.NoError(t, err)
		auth := connect.WithInterceptors(connect.UnaryInterceptorFunc(func(next connect.UnaryFunc) connect.UnaryFunc {
			return func(ctx context.Context, request connect.AnyRequest) (connect.AnyResponse, error) {
				request.Header().Set("Authorization", "Bearer "+token)
				return next(ctx, request)
			}
		}))
		clients = append(clients, nexusv1connect.NewEconomyServiceClient(server.Client(), server.URL, auth))
	}
	return clients
}

func TestEconomyLobbyTokenRequiresActorPresence(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		s.config.Creators["creator"] = Creator{PlayerUUID: carol, BasisPoints: 100}
		for _, player := range []string{alice, bob} {
			require.NoError(t, s.Grant(ctx, GrantRequest{
				PlayerUUID: player, Source: "test", IdempotencyKey: "seed", Reason: "test funds", Gems: 200,
			}))
		}
		clients := economyClient(t, s, platform.Claims{Role: "lobby", Subject: "server:lobby", ServerUID: "current"},
			platform.Claims{Role: "proxy", Subject: "proxy:edge"})
		lobby, proxy := clients[0], clients[1]
		_, err := lobby.GiftProduct(ctx, connect.NewRequest(&v1.GiftProductRequest{
			PlayerUuid: bob, RecipientUuid: alice, ProductId: "supernova", Currency: gems, IdempotencyKey: "gift",
		}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		_, err = lobby.PurchaseProduct(ctx, connect.NewRequest(&v1.PurchaseProductRequest{
			PlayerUuid: bob, ProductId: "sea-crown", Currency: gems, IdempotencyKey: "buy",
		}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		_, err = lobby.SetCreatorCode(ctx, connect.NewRequest(&v1.SetCreatorCodeRequest{PlayerUuid: bob, Code: "creator"}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		_, err = lobby.ListEconomyPurchases(ctx, connect.NewRequest(&v1.ListEconomyPurchasesRequest{PlayerUuid: bob}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		balance(t, store, bob, 0, 200)

		_, err = lobby.GiftProduct(ctx, connect.NewRequest(&v1.GiftProductRequest{
			PlayerUuid: alice, RecipientUuid: bob, ProductId: "supernova", Currency: gems, IdempotencyKey: "gift",
		}))
		require.NoError(t, err, "the recipient may be elsewhere")
		_, err = lobby.PurchaseProduct(ctx, connect.NewRequest(&v1.PurchaseProductRequest{
			PlayerUuid: alice, ProductId: "sea-crown", Currency: gems, IdempotencyKey: "buy",
		}))
		require.NoError(t, err)
		_, err = lobby.SetCreatorCode(ctx, connect.NewRequest(&v1.SetCreatorCodeRequest{PlayerUuid: alice, Code: "creator"}))
		require.NoError(t, err)
		_, err = lobby.ListEconomyPurchases(ctx, connect.NewRequest(&v1.ListEconomyPurchasesRequest{PlayerUuid: alice}))
		require.NoError(t, err)
		_, err = proxy.ListEconomyPurchases(ctx, connect.NewRequest(&v1.ListEconomyPurchasesRequest{PlayerUuid: bob}))
		require.NoError(t, err)
	})
}

func TestEconomyGameReadsRequireOptInKindAndPresence(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		clients := economyClient(t, s,
			platform.Claims{Role: "server", Subject: "server:persistent", ServerUID: "current"},
			platform.Claims{Role: "server", Subject: "server:duels-moderation", ServerUID: "current"},
			platform.Claims{Role: "server", Subject: "server:duels-game-reads", ServerUID: "current"})
		_, err := clients[0].GetWallet(t.Context(), connect.NewRequest(&v1.GetWalletRequest{PlayerUuid: bob}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		_, err = clients[1].GetWallet(t.Context(), connect.NewRequest(&v1.GetWalletRequest{PlayerUuid: alice}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		_, err = clients[2].GetWallet(t.Context(), connect.NewRequest(&v1.GetWalletRequest{PlayerUuid: bob}))
		require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err))
		_, err = clients[2].GetWallet(t.Context(), connect.NewRequest(&v1.GetWalletRequest{PlayerUuid: alice}))
		require.NoError(t, err)
	})
}

func TestGiftChecksReviewedCatalogEntry(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		require.NoError(t, s.Grant(ctx, GrantRequest{
			PlayerUUID: alice, Source: "test", IdempotencyKey: "seed", Reason: "test funds", Gems: 300,
		}))
		client := economyClient(t, s, platform.Claims{Role: "proxy", Subject: "proxy:edge"})[0]
		product := s.config.byID["sea-crown"]
		reviewed := proto.CloneOf(product)
		product.Price.Gems = 200
		msg := &v1.GiftProductRequest{PlayerUuid: alice, RecipientUuid: bob, ProductId: product.Id, Currency: gems,
			ExpectedProduct: reviewed, IdempotencyKey: "gift"}
		_, err := client.GiftProduct(ctx, connect.NewRequest(msg))
		require.Equal(t, connect.CodeFailedPrecondition, connect.CodeOf(err))
		balance(t, store, alice, 0, 300)
		a, err := store.read(ctx, bob)
		require.NoError(t, err)
		require.Empty(t, a.Items)

		msg.ExpectedProduct = proto.CloneOf(product)
		first, err := client.GiftProduct(ctx, connect.NewRequest(msg))
		require.NoError(t, err)
		product.Price.Gems = 250
		replay, err := client.GiftProduct(ctx, connect.NewRequest(msg))
		require.NoError(t, err)
		require.True(t, proto.Equal(first.Msg, replay.Msg))
		balance(t, store, alice, 0, 100)
	})
}
