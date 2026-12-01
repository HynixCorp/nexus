package controlplane

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	"errors"
	"fmt"
	"log/slog"
	mathrand "math/rand/v2"
	"net/url"
	"strings"
	"sync"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/InfinityZ25/nexus/services/internal/platform/workload"
	"github.com/nats-io/jwt/v2"
	"github.com/nats-io/nats.go"
	"github.com/nats-io/nkeys"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	authSubject          = "$SYS.REQ.USER.AUTH"
	authQueue            = "nexus-workload-auth"
	authRequestAudience  = "nats-authorization-request"
	authRequestKeyHeader = "Nats-Server-Xkey"
	// authWorkers bounds concurrent authorizations during a reconnect wave.
	authWorkers = 16
	// DefaultNATSConnectionTTL bounds a workload's broker connection. The broker
	// closes it at expiry and the client must authorize again, which bounds how
	// long a deleted server or a replaced Secret keeps a live connection.
	DefaultNATSConnectionTTL = time.Hour
)

// NATSAuth is the broker's auth callout service for MinecraftServer workloads.
//
// A workload logs in as nexus-server-<id> with the password from its owned
// Secret. The broker forwards the login to this service, which answers with a
// user grant limited to that server's heartbeat subject, match-result subject
// and nexus_servers key. Static broker users bypass the callout.
type NATSAuth struct {
	endpoint        url.URL
	signer          nkeys.KeyPair
	curve           nkeys.KeyPair
	issuer, account string
	connectionTTL   time.Duration
}

// NewNATSAuth configures the callout. endpoint is the broker URL written into
// workload Secrets, account the broker account workloads join, signingSeed the
// account seed whose public key the broker trusts as callout issuer, and
// curveSeed the X25519 seed that decrypts the broker's requests.
func NewNATSAuth(endpoint, account string, signingSeed, curveSeed []byte) (*NATSAuth, error) {
	u, err := url.Parse(endpoint)
	if err != nil || u.User != nil || u.Hostname() == "" || u.Path != "" || u.RawQuery != "" || u.Fragment != "" ||
		(u.Scheme != "nats" && u.Scheme != "tls") {
		return nil, errors.New("workload NATS URL must be a nats:// or tls:// broker endpoint without credentials")
	}
	if account == "" {
		return nil, errors.New("workload NATS account is required")
	}
	signer, err := nkeys.FromSeed(signingSeed)
	if err != nil {
		return nil, errors.New("invalid NATS auth account seed")
	}
	issuer, err := signer.PublicKey()
	if err != nil || !nkeys.IsValidPublicAccountKey(issuer) {
		signer.Wipe()
		return nil, errors.New("NATS auth signing seed must be an account seed")
	}
	curve, err := nkeys.FromCurveSeed(curveSeed)
	if err != nil {
		signer.Wipe()
		return nil, errors.New("invalid NATS auth curve seed")
	}
	return &NATSAuth{
		endpoint: *u, account: account, signer: signer, curve: curve, issuer: issuer,
		connectionTTL: DefaultNATSConnectionTTL,
	}, nil
}

// Close discards the callout's private keys. Stop the callout subscription first.
func (a *NATSAuth) Close() {
	a.signer.Wipe()
	a.curve.Wipe()
}

// UseNATSAuth enables issuance of per-server broker URLs. Call it after
// UseCredentialIssuance and before starting the service workers.
func (s *Service) UseNATSAuth(auth *NATSAuth) {
	s.credentials.nats = auth
}

// issueURL keeps a stored URL that still names this server and endpoint and
// otherwise returns one with a fresh password.
func (a *NATSAuth) issueURL(serverID string, current []byte) []byte {
	if a.password(serverID, current) != "" {
		return current
	}
	u := a.endpoint
	u.User = url.UserPassword(workload.NATSUser(serverID), rand.Text())
	return []byte(u.String())
}

// password returns the secret of a stored URL issued to the server for the
// configured endpoint, or "" for anything else.
func (a *NATSAuth) password(id string, raw []byte) string {
	u, err := url.Parse(string(raw))
	if err != nil || u.User.Username() != workload.NATSUser(id) {
		return ""
	}
	password, _ := u.User.Password()
	u.User = nil
	if u.String() != a.endpoint.String() {
		return ""
	}
	return password
}

// StartNATSAuth answers the broker's authorization requests on this replica
// until the returned function is called. Replicas share one queue group.
func (s *Service) StartNATSAuth(ctx context.Context, conn *nats.Conn) (func(), error) {
	auth := s.credentials.nats
	ctx, stop := context.WithCancel(ctx)
	var pending sync.WaitGroup
	slots := make(chan struct{}, authWorkers)
	sub, err := conn.QueueSubscribe(authSubject, authQueue, func(msg *nats.Msg) {
		select {
		case slots <- struct{}{}:
		case <-ctx.Done():
			return
		}
		pending.Go(func() {
			defer func() { <-slots }()
			attempt, cancel := context.WithTimeout(ctx, 2*time.Second)
			defer cancel()
			auth.respond(attempt, msg, s)
		})
	})
	if err != nil {
		stop()
		return nil, err
	}
	closeAuth := func() {
		_ = sub.Unsubscribe()
		stop()
		pending.Wait()
	}
	if err := conn.FlushTimeout(2 * time.Second); err != nil {
		closeAuth()
		return nil, err
	}
	return closeAuth, nil
}

// respond answers one authorization request. A request that is not a valid,
// encrypted request from the broker for this issuer gets no reply, and the
// broker rejects the login when its authorization timeout elapses.
func (a *NATSAuth) respond(ctx context.Context, msg *nats.Msg, s *Service) {
	if !strings.HasPrefix(msg.Reply, "$SYS._INBOX.") || ctx.Err() != nil {
		return
	}
	serverKey := msg.Header.Get(authRequestKeyHeader)
	raw, err := a.curve.Open(msg.Data, serverKey)
	if err != nil {
		return
	}
	defer clear(raw)
	request, err := jwt.DecodeAuthorizationRequestClaims(string(raw))
	if err != nil || request.Audience != authRequestAudience || request.Subject != a.issuer ||
		request.Issuer != request.Server.ID || request.Server.XKey != serverKey {
		return
	}
	validation := jwt.CreateValidationResults()
	request.Validate(validation)
	if len(validation.Issues) != 0 {
		return
	}

	response := jwt.NewAuthorizationResponseClaims(request.UserNkey)
	response.Audience = request.Server.ID
	response.Expires = request.Expires
	id, ok := strings.CutPrefix(request.ConnectOptions.Username, workload.NATSUserPrefix)
	if ok && validLabel(id) {
		response.Jwt, err = a.grant(ctx, s, request, id)
		if err != nil {
			s.log.WarnContext(ctx, "workload NATS authorization failed", slog.String("server_id", id), slog.Any("error", err))
		}
	}
	if response.Jwt == "" {
		response.Error = "invalid workload credentials"
	}
	token, err := response.Encode(a.signer)
	if err != nil {
		return
	}
	encrypted, err := a.curve.Seal([]byte(token), serverKey)
	if err == nil {
		_ = msg.Respond(encrypted)
	}
}

// grant returns a signed user grant when the login matches the live server's
// owned Secret, and "" when it does not.
func (a *NATSAuth) grant(ctx context.Context, s *Service, req *jwt.AuthorizationRequestClaims, id string) (string, error) {
	var cr api.MinecraftServer
	key := client.ObjectKey{Namespace: s.config.Namespace, Name: id}
	// The informer may still be starting on this replica: bound the cached read
	// so the direct read keeps most of the authorization budget.
	cached, cancel := context.WithTimeout(ctx, 250*time.Millisecond)
	err := s.catalog.Get(cached, key, &cr)
	cancel()
	if err != nil && !kerrors.IsNotFound(err) {
		err = s.kube.Get(ctx, key, &cr)
	}
	if err != nil {
		return "", client.IgnoreNotFound(err)
	}
	if cr.UID == "" || cr.Spec.ServerID != id || !cr.DeletionTimestamp.IsZero() {
		return "", nil
	}

	var secret core.Secret
	key.Name = workload.NATSSecretPrefix + id
	if err := s.kube.Get(ctx, key, &secret); err != nil {
		return "", client.IgnoreNotFound(err)
	}
	if !ownedCredential(&secret, &cr) || !secret.DeletionTimestamp.IsZero() {
		return "", nil
	}
	expected := a.password(id, secret.Data[workload.NATSURLKey])
	if expected == "" || subtle.ConstantTimeCompare([]byte(expected), []byte(req.ConnectOptions.Password)) != 1 {
		return "", nil
	}

	claims := jwt.NewUserClaims(req.UserNkey)
	claims.Name = workload.NATSUser(id)
	claims.Audience = a.account
	// Spread expiries so one broker restart does not make every workload
	// authorize again at the same moment each period.
	claims.Expires = time.Now().Add(a.connectionTTL + mathrand.N(a.connectionTTL/4+1)).Unix()
	workloadPermissions(&claims.Permissions, id, cr.Spec.Kind, workload.ModerationEnabled(s.config.PaperModeration, cr.Spec.Kind))
	token, err := claims.Encode(a.signer)
	if err != nil {
		return "", fmt.Errorf("sign workload NATS grant: %w", err)
	}
	return token, nil
}

// workloadPermissions limits a pod's agent and Paper connections to its own
// server. Replies arrive only under the login's own inbox prefix, so one
// server cannot read another server's request replies.
func workloadPermissions(permissions *jwt.Permissions, id string, kind api.ServerKind, moderation bool) {
	permissions.Pub.Allow.Add(
		"nexus.server.heartbeat."+id, matchSubject+"."+id,
		"$JS.API.STREAM.INFO.KV_"+serverBucket, "$KV."+serverBucket+"."+id,
	)
	permissions.Sub.Allow.Add(workload.NATSInboxPrefix(id) + ".>")
	if kind == api.KindLobby {
		// Lobbies watch the server directory and read player locations.
		permissions.Pub.Allow.Add(
			"$JS.API.INFO", "$JS.API.STREAM.INFO.KV_"+playerBucket,
			"$JS.API.CONSUMER.CREATE.KV_"+serverBucket+".>", "$JS.API.CONSUMER.DELETE.KV_"+serverBucket+".>",
			"$JS.API.CONSUMER.INFO.KV_"+serverBucket+".>", "$JS.FC.KV_"+serverBucket+".>",
			"$JS.API.DIRECT.GET.KV_"+serverBucket+".>", "$JS.API.STREAM.MSG.GET.KV_"+serverBucket,
			"$JS.API.DIRECT.GET.KV_"+playerBucket+".>", "$JS.API.STREAM.MSG.GET.KV_"+playerBucket,
		)
		permissions.Sub.Allow.Add("nexus.server.heartbeat.*", lifecycleSubject, assignmentSubject)
	}
	if moderation {
		permissions.Sub.Allow.Add(punishmentSubject, reportSubject)
	}
}
