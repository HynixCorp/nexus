package platform

import (
	"crypto/ed25519"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"
)

const tokenHeader = "eyJhbGciOiJFZERTQSIsInR5cCI6IkpXVCJ9"

// Claims are the identity and optional time bounds in a Nexus service token.
type Claims struct {
	Subject   string `json:"sub"`
	Role      string `json:"role"`
	ExpiresAt int64  `json:"exp,omitempty"`
	NotBefore int64  `json:"nbf,omitempty"`
	IssuedAt  int64  `json:"iat,omitempty"`
	ServerUID string `json:"server_uid,omitempty"`
	// Generation is the workload revocation generation of an issued server
	// token. The control plane rejects generations it has retired.
	Generation int64 `json:"gen,omitempty"`
}

// DecodeEd25519 decodes a standard or URL-safe base64 Ed25519 key.
func DecodeEd25519(value string) ([]byte, error) {
	for _, codec := range []*base64.Encoding{base64.StdEncoding, base64.RawStdEncoding, base64.URLEncoding, base64.RawURLEncoding} {
		if key, err := codec.DecodeString(strings.TrimSpace(value)); err == nil {
			return key, nil
		}
	}
	return nil, errors.New("invalid base64 Ed25519 key")
}

// SignToken signs Nexus service claims with Ed25519.
func SignToken(privateKey ed25519.PrivateKey, claims Claims) (string, error) {
	if len(privateKey) != ed25519.PrivateKeySize {
		return "", errors.New("invalid Ed25519 private key length")
	}
	if err := validateClaims(claims, time.Now()); err != nil {
		return "", err
	}
	payload, err := json.Marshal(claims)
	if err != nil {
		return "", err
	}
	unsigned := tokenHeader + "." + base64.RawURLEncoding.EncodeToString(payload)
	signature := ed25519.Sign(privateKey, []byte(unsigned))
	return unsigned + "." + base64.RawURLEncoding.EncodeToString(signature), nil
}

// VerifyToken checks a service token signature, identity, and optional time bounds.
func VerifyToken(publicKey ed25519.PublicKey, token string, now time.Time) (Claims, error) {
	var claims Claims
	parts := strings.Split(token, ".")
	if len(parts) != 3 || len(publicKey) != ed25519.PublicKeySize || len(token) > 8192 {
		return claims, errors.New("invalid service token")
	}
	signature, err := base64.RawURLEncoding.DecodeString(parts[2])
	if err != nil || !ed25519.Verify(publicKey, []byte(parts[0]+"."+parts[1]), signature) {
		return claims, errors.New("invalid service token signature")
	}
	header, err := base64.RawURLEncoding.DecodeString(parts[0])
	var fields struct{ Alg, Crit json.RawMessage }
	if err != nil || json.Unmarshal(header, &fields) != nil || string(fields.Alg) != `"EdDSA"` || fields.Crit != nil {
		return claims, errors.New("invalid service token header")
	}
	payload, err := base64.RawURLEncoding.DecodeString(parts[1])
	if err != nil || json.Unmarshal(payload, &claims) != nil {
		return claims, errors.New("invalid service token claims")
	}
	return claims, validateClaims(claims, now)
}

func validateClaims(claims Claims, now time.Time) error {
	prefix, name, ok := strings.Cut(claims.Subject, ":")
	if !ok || name == "" || strings.ContainsAny(name, " \r\n\t:") {
		return errors.New("invalid service token subject")
	}
	switch claims.Role {
	case "server", "proxy", "agent", "admin":
	case "lobby":
		if prefix == "server" {
			break
		}
		fallthrough
	default:
		return fmt.Errorf("invalid service token role %q", claims.Role)
	}
	if prefix != claims.Role && claims.Role != "lobby" {
		return errors.New("service token subject and role disagree")
	}
	if claims.Generation < 0 || claims.Generation != 0 && claims.ServerUID == "" {
		return errors.New("service token generation needs a bound server")
	}
	if claims.ExpiresAt != 0 && now.Unix() >= claims.ExpiresAt ||
		claims.NotBefore != 0 && now.Unix() < claims.NotBefore {
		return errors.New("service token outside its validity period")
	}
	return nil
}
