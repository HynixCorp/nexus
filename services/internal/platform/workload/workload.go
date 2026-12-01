// Package workload names the credentials the control plane issues to one
// MinecraftServer and the operator and agent consume. It stays free of service
// dependencies so the pod agent can import it.
package workload

import api "github.com/InfinityZ25/nexus/services/api/v1alpha1"

const (
	// NATSUserPrefix precedes the server ID in a per-server broker login.
	NATSUserPrefix = "nexus-server-"
	// NATSSecretPrefix precedes the server ID in the owned Secret holding its broker URL.
	NATSSecretPrefix = "nexus-nats-server-"
	// NATSURLKey is the Secret key and pod variable holding the broker URL.
	NATSURLKey = "NEXUS_NATS_URL"

	// TokenSecretPrefix precedes the server ID in the owned control-plane token Secret.
	TokenSecretPrefix = "nexus-token-"
	// TokenKey is the Secret key and pod variable holding the control-plane token.
	TokenKey = "NEXUS_TOKEN"
	// TokenGenerationAnnotation records, on the token Secret, the revocation
	// generation its token was signed for.
	TokenGenerationAnnotation = "nexus.jcedeno.us/token-generation"
)

// NATSUser returns the broker login reserved for one server.
func NATSUser(serverID string) string { return NATSUserPrefix + serverID }

// NATSInboxPrefix returns the only reply prefix a per-server broker login may subscribe to.
func NATSInboxPrefix(serverID string) string { return "_INBOX." + NATSUser(serverID) }

// ModerationEnabled reports whether a Paper workload of this kind enforces
// moderation and therefore receives its control-plane token and event grants.
func ModerationEnabled(enabled bool, kind api.ServerKind) bool {
	switch kind {
	case api.KindLobby, api.KindPersistent, api.KindMinigame, api.KindCustomGame:
		return enabled
	default:
		return false
	}
}
