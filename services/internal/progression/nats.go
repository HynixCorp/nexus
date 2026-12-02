package progression

import (
	"context"
	"crypto/ed25519"
	"errors"
	"log/slog"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/nats-io/nats.go"
)

// RunMatches applies only results admitted and signed by the control plane.
func (s *Service) RunMatches(ctx context.Context, conn *nats.Conn, key ed25519.PublicKey, log *slog.Logger) error {
	return matchresult.Run(ctx, conn, key, "nexus-controlplane-progression", func(ctx context.Context, event *v1.MatchResultEvent) error {
		err := s.Ingest(ctx, event, event.GetResult().GetDurationSeconds() >= int64(matchresult.MinDuration/time.Second))
		if errors.Is(err, errInvalidMatch) {
			return matchresult.ErrInvalid
		}
		return err
	}, log)
}
