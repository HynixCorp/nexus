package economy

import (
	"context"
	"crypto/ed25519"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/webauth"
	"github.com/stretchr/testify/require"
	"google.golang.org/protobuf/types/known/timestamppb"
)

func TestWebEconomyAdminReads(t *testing.T) {
	eachStore(t, func(t *testing.T, store Store) {
		s := fixture(t, store)
		ctx := t.Context()
		for _, product := range s.config.products {
			if product.Id == "gems-1100" {
				product.AvailableFrom = timestamppb.New(s.now().Add(time.Hour))
			}
		}
		require.NoError(t, s.Grant(ctx, GrantRequest{
			PlayerUUID: bob, Source: "test", IdempotencyKey: "initial", Reason: "Test purchases", Coins: 5000,
		}))
		purchase, _, err := s.purchaseVirtual(ctx, virtualPurchase{
			Payer: bob, Recipient: bob, Product: "ember-burst", Key: "purchase", Currency: coins,
		})
		require.NoError(t, err)
		public, key, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		_, webKey, err := ed25519.GenerateKey(nil)
		require.NoError(t, err)
		const origin = "http://localhost"
		auth, err := webauth.New(webauth.Config{SigningKey: webKey, ServiceKey: public,
			Origin: origin, Store: webauth.NewMemoryStore()})
		require.NoError(t, err)
		credential := func(role, subject string) string {
			token, err := platform.SignToken(key, platform.Claims{Role: role, Subject: subject})
			require.NoError(t, err)
			return "Bearer " + token
		}
		issue := connect.NewRequest(&v1.CreateLinkCodeRequest{Player: &v1.PlayerRef{Uuid: alice, Name: "Alice"}})
		issue.Header().Set("Authorization", credential("proxy", "proxy:test"))
		code, err := auth.CreateLinkCode(ctx, issue)
		require.NoError(t, err)
		redeem := connect.NewRequest(&v1.RedeemLinkCodeRequest{Code: code.Msg.Code})
		redeem.Header().Set("Origin", origin)
		session, err := auth.RedeemLinkCode(ctx, redeem)
		require.NoError(t, err)
		cookies := (&http.Response{Header: session.Header()}).Cookies()
		require.NotEmpty(t, cookies)
		signedIn := func(header http.Header) {
			header.Set("Origin", origin)
			header.Set("Cookie", cookies[0].Name+"="+cookies[0].Value)
		}
		var roles atomic.Value
		roles.Store([]string{})
		_, handler := s.Handler(public, nil, nil, func(_ context.Context, id string) ([]string, error) {
			if id == alice {
				return roles.Load().([]string), nil
			}
			return nil, nil
		})
		server := httptest.NewServer(auth.Middleware(handler))
		t.Cleanup(server.Close)
		client := nexusv1connect.NewEconomyServiceClient(server.Client(), server.URL)
		report := &v1.GetCreatorPayoutsRequest{From: timestamppb.New(s.now().Add(-time.Hour)), Until: timestamppb.New(s.now().Add(time.Hour))}
		for _, test := range []struct {
			role  string
			admin bool
		}{
			{"player", false}, {"senior_moderator", false}, {"admin", true}, {"owner", true}, {"demoted", false},
		} {
			t.Run(test.role, func(t *testing.T) {
				roles.Store([]string{test.role})
				publicCatalog := connect.NewRequest(&v1.ListCatalogRequest{})
				signedIn(publicCatalog.Header())
				available, err := client.ListCatalog(ctx, publicCatalog)
				require.NoError(t, err)
				require.True(t, hasCatalogProduct(available.Msg, "gems-500"))
				require.False(t, hasCatalogProduct(available.Msg, "gems-1100"))
				payouts := connect.NewRequest(report)
				history := connect.NewRequest(&v1.ListEconomyPurchasesRequest{PlayerUuid: bob})
				signedIn(payouts.Header())
				signedIn(history.Header())
				catalog := connect.NewRequest(&v1.ListCatalogRequest{IncludeUnavailable: true})
				signedIn(catalog.Header())
				listed, catalogErr := client.ListCatalog(ctx, catalog)
				_, reportErr := client.GetCreatorPayouts(ctx, payouts)
				result, historyErr := client.ListEconomyPurchases(ctx, history)
				if test.admin {
					require.NoError(t, catalogErr)
					require.Equal(t, "no-store", listed.Header().Get("Cache-Control"))
					require.True(t, hasCatalogProduct(listed.Msg, "gems-1100"))
					require.NoError(t, reportErr)
					require.NoError(t, historyErr)
					require.Len(t, result.Msg.Purchases, 1)
					require.Equal(t, purchase.Id, result.Msg.Purchases[0].Id)
				} else {
					require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(catalogErr), catalogErr)
					require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(reportErr), reportErr)
					require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(historyErr), historyErr)
				}
				self := connect.NewRequest(&v1.ListEconomyPurchasesRequest{})
				signedIn(self.Header())
				own, err := client.ListEconomyPurchases(ctx, self)
				require.NoError(t, err)
				require.Empty(t, own.Msg.Purchases)
				wallet := connect.NewRequest(&v1.GetWalletRequest{PlayerUuid: bob})
				signedIn(wallet.Header())
				_, err = client.GetWallet(ctx, wallet)
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), err)
				adjust := connect.NewRequest(&v1.AdjustEconomyBalanceRequest{
					PlayerUuid: alice, Reason: "Test adjustments", IdempotencyKey: "test-adjust", Currency: coins, Delta: 10,
				})
				grant := connect.NewRequest(&v1.GrantEconomyItemRequest{
					PlayerUuid: alice, Reason: "Test item", IdempotencyKey: "test-grant", ItemId: "ember-burst",
				})
				revoke := connect.NewRequest(&v1.RevokeEconomyItemRequest{
					PlayerUuid: alice, Reason: "Test revocation", IdempotencyKey: "test-revoke", ItemId: "ember-burst",
				})
				signedIn(adjust.Header())
				signedIn(grant.Header())
				signedIn(revoke.Header())
				_, err = client.AdjustEconomyBalance(ctx, adjust)
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), err)
				_, err = client.GrantEconomyItem(ctx, grant)
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), err)
				_, err = client.RevokeEconomyItem(ctx, revoke)
				require.Equal(t, connect.CodePermissionDenied, connect.CodeOf(err), err)
			})
		}
		_, err = client.GetCreatorPayouts(ctx, connect.NewRequest(report))
		require.Equal(t, connect.CodeUnauthenticated, connect.CodeOf(err), err)
		operator := connect.NewRequest(report)
		operator.Header().Set("Authorization", credential("admin", "admin:operator"))
		_, err = client.GetCreatorPayouts(ctx, operator)
		require.NoError(t, err)
		for _, test := range []struct {
			name, credential string
			include          bool
			code             connect.Code
		}{
			{"public catalog", "", false, 0},
			{"anonymous include", "", true, connect.CodePermissionDenied},
			{"lobby include", credential("lobby", "server:lobby"), true, connect.CodePermissionDenied},
			{"operator include", credential("admin", "admin:operator"), true, 0},
		} {
			t.Run(test.name, func(t *testing.T) {
				req := connect.NewRequest(&v1.ListCatalogRequest{IncludeUnavailable: test.include})
				req.Header().Set("Authorization", test.credential)
				res, err := client.ListCatalog(ctx, req)
				if test.code != 0 {
					require.Equal(t, test.code, connect.CodeOf(err), err)
					return
				}
				require.NoError(t, err)
				require.Equal(t, test.include, hasCatalogProduct(res.Msg, "gems-1100"))
			})
		}
	})
}

func hasCatalogProduct(catalog *v1.ListCatalogResponse, id string) bool {
	for _, product := range catalog.Products {
		if product.Id == id {
			return true
		}
	}
	return false
}
