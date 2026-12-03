package controlplane

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"strings"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	"github.com/nats-io/jwt/v2"
	"github.com/nats-io/nats.go"
	core "k8s.io/api/core/v1"
)

const natsConnzPing = "$SYS.REQ.SERVER.PING.CONNZ"

// natsGrantVersion identifies the Secret incarnation, password and effective ACL. The
// broker exposes the signed grant name in CONNZ, so put the version there.
func natsGrantVersion(cr *api.MinecraftServer, secret *core.Secret, permissions jwt.Permissions) string {
	hash := sha256.New()
	for _, value := range []string{string(cr.UID), string(secret.UID), secret.Annotations[tokenGeneration]} {
		hash.Write([]byte(value))
		hash.Write([]byte{0})
	}
	// Permissions are a concrete JWT structure containing only JSON scalar and list fields.
	_ = json.NewEncoder(hash).Encode(permissions)
	hash.Write(secret.Data[workload.NATSURLKey])
	return hex.EncodeToString(hash.Sum(nil))
}

// RunNATSRevocation disconnects workloads whose grant no longer matches their
// live credential. A full broker sweep recovers changes made while the
// controller was offline, including deletion or same-name Secret replacement.
func (s *Service) RunNATSRevocation(ctx context.Context, system *nats.Conn) error {
	return s.poll(ctx, "NATS workload revocation", 10*time.Second, 8*time.Second,
		func(attempt context.Context) error { return s.revokeNATSGrants(attempt, system) })
}

type natsClientGrant struct {
	ID      uint64    `json:"cid"`
	User    string    `json:"authorized_user"`
	Started time.Time `json:"start"`
}

type natsConnzReply struct {
	Server struct {
		ID string `json:"id"`
	} `json:"server"`
	Data *struct {
		Total       int               `json:"total"`
		Connections []natsClientGrant `json:"connections"`
	} `json:"data"`
	Error *struct {
		Description string `json:"description"`
		Code        int    `json:"code"`
	} `json:"error"`
}

func (s *Service) revokeNATSGrants(ctx context.Context, system *nats.Conn) error {
	if !system.IsConnected() {
		return nats.ErrDisconnected
	}
	inbox := nats.NewInbox()
	responses, err := system.SubscribeSync(inbox)
	if err != nil {
		return err
	}
	defer responses.Unsubscribe()
	if err := system.PublishRequest(natsConnzPing, inbox, s.natsConnzQuery(0)); err != nil {
		return err
	}
	var brokers []natsConnzReply
	for {
		// The cluster can return more than one reply to a PING.
		wait, cancel := context.WithTimeout(ctx, 500*time.Millisecond)
		message, err := responses.NextMsgWithContext(wait)
		cancel()
		if errors.Is(err, context.DeadlineExceeded) && len(brokers) != 0 {
			break
		}
		if err != nil {
			return fmt.Errorf("discover NATS brokers for revocation: %w", err)
		}
		page, err := decodeConnzReply(message.Data)
		if err != nil {
			return err
		}
		brokers = append(brokers, page)
	}

	var failures []error
	expected := make(map[string]string)
	verified := make(map[string]string)
	for _, broker := range brokers {
		connections, err := s.natsBrokerConnections(ctx, system, broker)
		if err != nil {
			failures = append(failures, err)
			continue
		}
		for _, connection := range connections {
			user, grant, _ := strings.Cut(connection.User, "@")
			id, workloadUser := strings.CutPrefix(user, workload.NATSUserPrefix)
			if !workloadUser || !validLabel(id) {
				continue
			}
			// In-progress handshakes can still report their original username.
			if grant == "" && time.Since(connection.Started) < 10*time.Second {
				continue
			}
			version, found := expected[id]
			if !found {
				cr, secret, err := s.natsCredential(ctx, s.catalog, id)
				if err != nil {
					failures = append(failures, err)
					continue
				}
				if secret != nil {
					version = natsGrantVersion(cr, secret, s.natsPermissions(cr))
				}
				expected[id] = version
			}
			if version != "" && grant == version {
				continue
			}
			// A standby's cache may already have authorized the new credential.
			// Confirm any apparent mismatch directly before disconnecting.
			version, found = verified[id]
			if !found {
				cr, secret, err := s.natsCredential(ctx, s.kube, id)
				if err != nil {
					failures = append(failures, err)
					continue
				}
				if secret != nil {
					version = natsGrantVersion(cr, secret, s.natsPermissions(cr))
				}
				verified[id] = version
			}
			if version == "" || grant != version {
				failures = append(failures, kickNATSClient(ctx, system, broker.Server.ID, connection.ID))
			}
		}
	}
	return errors.Join(failures...)
}

func (s *Service) natsConnzQuery(offset int) []byte {
	query := struct {
		Auth    bool   `json:"auth"`
		Account string `json:"acc"`
		Sort    string `json:"sort"`
		Offset  int    `json:"offset"`
		Limit   int    `json:"limit"`
	}{true, s.credentials.nats.account, "cid", offset, 256}
	raw, _ := json.Marshal(query)
	return raw
}

func decodeConnzReply(raw []byte) (natsConnzReply, error) {
	var reply natsConnzReply
	if err := json.Unmarshal(raw, &reply); err != nil {
		return reply, fmt.Errorf("decode NATS connection inventory: %w", err)
	}
	if reply.Error != nil {
		return reply, fmt.Errorf("NATS connection inventory rejected: %s", reply.Error.Description)
	}
	if reply.Data == nil || reply.Server.ID == "" || strings.ContainsAny(reply.Server.ID, ".*> \t\r\n") {
		return reply, errors.New("invalid NATS connection inventory reply")
	}
	return reply, nil
}

func (s *Service) natsBrokerConnections(ctx context.Context, system *nats.Conn, page natsConnzReply) ([]natsClientGrant, error) {
	connections := page.Data.Connections
	subject := "$SYS.REQ.SERVER." + page.Server.ID + ".CONNZ"
	for len(connections) < page.Data.Total && len(page.Data.Connections) > 0 {
		message, err := system.RequestWithContext(ctx, subject, s.natsConnzQuery(len(connections)))
		if err != nil {
			return nil, err
		}
		page, err = decodeConnzReply(message.Data)
		if err != nil {
			return nil, err
		}
		connections = append(connections, page.Data.Connections...)
	}
	return connections, nil
}

func kickNATSClient(ctx context.Context, system *nats.Conn, server string, clientID uint64) error {
	raw := fmt.Appendf(nil, `{"cid":%d}`, clientID)
	message, err := system.RequestWithContext(ctx, "$SYS.REQ.SERVER."+server+".KICK", raw)
	if err != nil {
		return err
	}
	var reply natsConnzReply
	if err := json.Unmarshal(message.Data, &reply); err != nil {
		return err
	}
	if reply.Error != nil && reply.Error.Code != 404 && reply.Error.Description != "no such client or leafnode id" {
		return fmt.Errorf("NATS disconnect rejected: %s", reply.Error.Description)
	}
	return nil
}
