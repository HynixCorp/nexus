package moderation

import (
	"context"
	"crypto/ed25519"
	"fmt"
	"strings"
	"time"

	"github.com/HynixCorp/nexus/services/internal/platform"
)

// VerifyEvidenceReader accepts direct staff credentials for access to private
// moderation evidence. The delegated Velocity credential requires its own
// player-scoped authorization.
func VerifyEvidenceReader(key ed25519.PublicKey, token string, now time.Time) (platform.Claims, error) {
	claims, err := verifyToken(key, token, now)
	if err != nil {
		return platform.Claims{}, err
	}
	if !staff(claims) || strings.HasPrefix(claims.Subject, delegatedPrefix) {
		return platform.Claims{}, fmt.Errorf("direct staff credentials are required")
	}
	return claims, nil
}

// HasActiveMute checks the same punishment records and scopes as chat moderation.
func HasActiveMute(ctx context.Context, store Store, player, server string, now time.Time) (bool, error) {
	punishments, err := store.Active(ctx, player, "", server, now)
	if err != nil {
		return false, err
	}
	for _, punishment := range punishments {
		if mute(punishment.Kind) {
			return true, nil
		}
	}
	return false, nil
}
