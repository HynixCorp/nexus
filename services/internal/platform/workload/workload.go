// Package workload names the credentials the control plane issues to one
// MinecraftServer and the operator and agent consume. It stays free of service
// dependencies so the pod agent can import it.
package workload

import api "github.com/HynixCorp/nexus/services/api/v1alpha1"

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
	// TokenGenerationAnnotation records the workload's revocation generation on
	// the MinecraftServer and on the Secret whose token was signed for it.
	TokenGenerationAnnotation = "nexus.jcedeno.us/token-generation"
	// TokenMountPath is the directory where the operator projects the token Secret.
	TokenMountPath = "/var/run/nexus/token"
	// TokenFileVariable tells the agent which file holds the renewable token.
	TokenFileVariable = "NEXUS_TOKEN_FILE"
	// OfficialRealmAnnotation identifies a control-plane managed official server.
	OfficialRealmAnnotation = "nexus.jcedeno.us/official-realm"
	// OfficialRecoveryAnnotation requires a saved world on replacement after
	// the realm's MinecraftServer was removed outside normal retirement.
	OfficialRecoveryAnnotation = "nexus.jcedeno.us/official-realm-recovery"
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

// TokenRole returns the control-plane role issued to a server's workload, or
// "" when the workload receives no token. Lobbies act for players. Player-owned
// worlds and moderation-enabled game servers receive a token scoped to themselves.
func TokenRole(kind api.ServerKind, ownerUUID string, paperModeration bool) string {
	switch {
	case kind == api.KindLobby:
		return "lobby"
	case kind == api.KindPersistent && ownerUUID != "":
		return "server"
	case kind != api.KindLimbo && ModerationEnabled(paperModeration, kind):
		return "server"
	default:
		return ""
	}
}

// IsGameServer reports whether a workload runs an official or custom game.
func IsGameServer(kind api.ServerKind) bool {
	return kind == api.KindMinigame || kind == api.KindCustomGame
}

// ControlTokenRole includes match reporting credentials for game workloads.
// Each RPC authorizes its scope against the live server kind and service settings.
func ControlTokenRole(kind api.ServerKind, ownerUUID string, paperModeration bool) string {
	if IsGameServer(kind) {
		return "server"
	}
	return TokenRole(kind, ownerUUID, paperModeration)
}
