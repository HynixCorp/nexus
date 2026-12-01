// Package billing exposes hosted checkout and provider webhooks for Nexus plans.
package billing

import (
	"context"
	"errors"
	"net/http"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/InfinityZ25/nexus/services/gen/nexus/v1/nexusv1connect"
	"github.com/InfinityZ25/nexus/services/internal/webauth"
)

// Payments starts checkout for a verified player and handles provider callbacks.
type Payments interface {
	Checkout(ctx context.Context, playerID, plan string) (string, error)
	Webhook() http.Handler
}

// Service serves billing RPCs after webauth.Middleware. A nil adapter disables billing.
type Service struct{ payments Payments }

// NewService wraps a payment provider in a browser-facing service.
func NewService(payments Payments) *Service { return &Service{payments: payments} }

// Handler returns the Connect mount path and handler.
func (s *Service) Handler() (string, http.Handler) {
	return nexusv1connect.NewBillingServiceHandler(s, connect.WithReadMaxBytes(4096))
}

// Webhook returns the provider callback handler.
func (s *Service) Webhook() http.Handler {
	if s.payments == nil {
		return http.NotFoundHandler()
	}
	return s.payments.Webhook()
}

// GetBillingStatus reports whether a provider was configured.
func (s *Service) GetBillingStatus(context.Context, *connect.Request[v1.GetBillingStatusRequest]) (*connect.Response[v1.GetBillingStatusResponse], error) {
	return connect.NewResponse(&v1.GetBillingStatusResponse{Enabled: s.payments != nil}), nil
}

var errPendingCheckout = errors.New("finish or wait for the current checkout session to expire")

// CreateCheckout opens checkout or subscription management for the current player.
func (s *Service) CreateCheckout(ctx context.Context, req *connect.Request[v1.CreateCheckoutRequest]) (*connect.Response[v1.CreateCheckoutResponse], error) {
	player := webauth.Session(ctx).GetPlayer().GetUuid()
	if player == "" {
		return nil, connect.NewError(connect.CodeUnauthenticated, errors.New("sign in to continue"))
	}
	if s.payments == nil {
		return nil, connect.NewError(connect.CodeFailedPrecondition, errors.New("checkout is disabled"))
	}
	plan := req.Msg.Plan
	if plan != "plus" && plan != "pro" && plan != "manage" {
		return nil, connect.NewError(connect.CodeInvalidArgument, errors.New("choose Plus or Pro"))
	}
	address, err := s.payments.Checkout(ctx, player, plan)
	switch {
	case errors.Is(err, errPendingCheckout):
		return nil, connect.NewError(connect.CodeFailedPrecondition, err)
	case err != nil:
		return nil, connect.NewError(connect.CodeUnavailable, errors.New("billing is temporarily unavailable"))
	}
	return connect.NewResponse(&v1.CreateCheckoutResponse{CheckoutUrl: address}), nil
}
