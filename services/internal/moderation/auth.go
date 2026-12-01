package moderation

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"strings"
	"time"

	"github.com/InfinityZ25/nexus/services/internal/platform"
)

const tokenHeader = "eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9"
const delegatedPrefix = "moderator:proxy/"

// SignModeratorToken issues a time-limited Ed25519 moderation credential using the
// control-plane signing key. Name is a staff identity or "proxy/<proxy-id>" for a
// trusted Velocity proxy that enforces command permissions and supplies staff UUIDs.
func SignModeratorToken(key ed25519.PrivateKey, name string, now, expires time.Time) (string, error) {
	claims := platform.Claims{Subject: "moderator:" + name, Role: "moderator", IssuedAt: now.Unix(), ExpiresAt: expires.Unix()}
	if len(key) != ed25519.PrivateKeySize || !validModerator(claims, now) {
		return "", errors.New("invalid moderator signing key or claims")
	}
	payload, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	unsigned := tokenHeader + "." + base64.RawURLEncoding.EncodeToString(payload)
	return unsigned + "." + base64.RawURLEncoding.EncodeToString(ed25519.Sign(key, []byte(unsigned))), nil
}

func verifyToken(key ed25519.PublicKey, token string, now time.Time) (platform.Claims, error) {
	claims, err := platform.VerifyToken(key, token, now)
	if err == nil {
		return claims, nil
	}
	// The shared verifier has a closed role set. Only accept locally minted moderator
	// tokens with the exact EdDSA header, verified by the same public key.
	parts := strings.Split(token, ".")
	if len(parts) != 3 || len(token) > 8192 || parts[0] != tokenHeader || len(key) != ed25519.PublicKeySize {
		return platform.Claims{}, err
	}
	signature, sigErr := base64.RawURLEncoding.DecodeString(parts[2])
	if sigErr != nil || !ed25519.Verify(key, []byte(parts[0]+"."+parts[1]), signature) {
		return platform.Claims{}, err
	}
	payload, payloadErr := base64.RawURLEncoding.DecodeString(parts[1])
	if payloadErr != nil || json.Unmarshal(payload, &claims) != nil || !validModerator(claims, now) {
		return platform.Claims{}, err
	}
	return claims, nil
}

func validModerator(claims platform.Claims, now time.Time) bool {
	name, _ := strings.CutPrefix(claims.Subject, "moderator:")
	name, _ = strings.CutPrefix(name, "proxy/")
	return claims.Role == "moderator" && strings.HasPrefix(claims.Subject, "moderator:") &&
		serverPattern.MatchString(name) && claims.ExpiresAt > now.Unix() && claims.NotBefore <= now.Unix()
}

func staff(claims platform.Claims) bool   { return claims.Role == "admin" || claims.Role == "moderator" }
func backend(claims platform.Claims) bool { return claims.Role == "server" || claims.Role == "lobby" }
