package controlplane

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"maps"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"github.com/HynixCorp/nexus/services/internal/platform/workload"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/util/workqueue"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	accessKey        = "AWS_ACCESS_KEY_ID"
	secretKey        = "AWS_SECRET_ACCESS_KEY"
	lobbyToken       = workload.TokenKey
	iamCleanup       = "nexus.jcedeno.us/snapshot-credentials"
	issuerAnnotation = "nexus.jcedeno.us/snapshot-issuer"
	// storageAnnotation and keyAnnotation record on the MinecraftServer where
	// its snapshot writer was issued and which provider key it is. Revocation
	// targets this record, not the issuer's current configuration.
	storageAnnotation = "nexus.jcedeno.us/snapshot-storage"
	keyAnnotation     = "nexus.jcedeno.us/snapshot-key-id"
	// policyAnnotation records on the snapshot Secret which revision of the
	// provider policy its writer was last granted.
	policyAnnotation = "nexus.jcedeno.us/snapshot-policy"

	// tokenGeneration holds the workload's current revocation generation. On
	// the MinecraftServer it is authoritative; on the token Secret it names
	// the generation the stored token was signed for.
	tokenGeneration = workload.TokenGenerationAnnotation
	// tokenPreviousUntil bounds how long the generation before the current
	// one is still accepted.
	tokenPreviousUntil = "nexus.jcedeno.us/token-previous-until"
	// tokenMounted records on the token Secret whether a pod may have started
	// with the stored token since it was signed.
	tokenMounted = "nexus.jcedeno.us/token-mounted"

	// DefaultWorkloadTokenTTL bounds an issued workload token. The stored token
	// is renewed once half of this lifetime has elapsed.
	DefaultWorkloadTokenTTL = 24 * time.Hour
	// MinWorkloadTokenTTL leaves room for Secret propagation to running pods.
	MinWorkloadTokenTTL = 10 * time.Minute
	// tokenRotationGrace keeps the previous generation valid while a pod that
	// raced a retirement rotation picks up the new token file.
	tokenRotationGrace = 2 * time.Minute
)

// SnapshotCredentials is the S3 access key pair projected into a snapshot pod.
type SnapshotCredentials struct {
	AccessKeyID, SecretAccessKey string
}

// SnapshotCredentialIssuer provisions S3 credentials for a snapshot server.
// Issue may be retried until Kubernetes stores the issued credentials.
type SnapshotCredentialIssuer interface {
	Issue(context.Context, *api.MinecraftServer) (SnapshotCredentials, error)
}

// issuedSnapshot is the provider identity recorded when a writer was issued.
// Empty fields belong to credentials issued before the record existed.
type issuedSnapshot struct {
	// Storage identifies where the writer is scoped, such as a B2 bucket ID.
	Storage string
	// KeyID is the provider's identifier for the issued key.
	KeyID string
}

type snapshotRevoker interface {
	provider() string
	// storage identifies where newly issued writers are scoped.
	storage() string
	// Revoke removes the server's writer using the identity recorded at issuance.
	Revoke(context.Context, *api.MinecraftServer, issuedSnapshot) error
}

// snapshotPolicyRefresher upgrades writers issued under an older policy revision.
type snapshotPolicyRefresher interface {
	policyRevision() string
	RefreshPolicy(context.Context, *api.MinecraftServer) error
}

// SharedSnapshotIssuer copies a deployment-provided writer key pair for every server.
type SharedSnapshotIssuer SnapshotCredentials

func (i SharedSnapshotIssuer) Issue(_ context.Context, _ *api.MinecraftServer) (SnapshotCredentials, error) {
	if i.AccessKeyID == "" || i.SecretAccessKey == "" {
		return SnapshotCredentials{}, errors.New("shared snapshot writer credentials are missing")
	}
	return SnapshotCredentials(i), nil
}

type serverCredentials struct {
	key       ed25519.PrivateKey
	snapshots SnapshotCredentialIssuer
	nats      *NATSAuth
	tokenTTL  time.Duration
	queueMu   sync.RWMutex
	queue     workqueue.TypedRateLimitingInterface[client.ObjectKey]
}

// UseCredentialIssuance enables workload token signing and snapshot credential issuance.
// Call it before starting the server informer or service workers.
func (s *Service) UseCredentialIssuance(key ed25519.PrivateKey, snapshots SnapshotCredentialIssuer) {
	s.credentials = &serverCredentials{
		key: key, snapshots: snapshots, tokenTTL: DefaultWorkloadTokenTTL,
		queue: newCredentialQueue(),
	}
}

func newCredentialQueue() workqueue.TypedRateLimitingInterface[client.ObjectKey] {
	return workqueue.NewTypedRateLimitingQueue(workqueue.DefaultTypedControllerRateLimiter[client.ObjectKey]())
}

// ResetCredentialQueue prepares a fresh queue before a new leader attaches its handlers.
func (s *Service) ResetCredentialQueue() {
	if c := s.credentials; c != nil {
		c.queueMu.Lock()
		defer c.queueMu.Unlock()
		c.queue.ShutDown()
		c.queue = newCredentialQueue()
	}
}

func (c *serverCredentials) credentialQueue() workqueue.TypedRateLimitingInterface[client.ObjectKey] {
	c.queueMu.RLock()
	defer c.queueMu.RUnlock()
	return c.queue
}

// UseWorkloadTokenTTL sets the lifetime of issued workload tokens. Call it
// after UseCredentialIssuance and before starting the service workers.
func (s *Service) UseWorkloadTokenTTL(ttl time.Duration) error {
	if ttl < MinWorkloadTokenTTL {
		return fmt.Errorf("workload token lifetime must be at least %s", MinWorkloadTokenTTL)
	}
	s.credentials.tokenTTL = ttl
	return nil
}

func (s *Service) enqueueCredentials(cr *api.MinecraftServer) {
	if s.credentials != nil && (s.credentials.nats != nil || s.credentialRole(cr) != "" || cr.Spec.Persistence.Mode == api.PersistenceSnapshot ||
		slices.Contains(cr.Finalizers, iamCleanup)) {
		s.credentials.credentialQueue().Add(client.ObjectKeyFromObject(cr))
	}
}

func (s *Service) runCredentialWorker(ctx context.Context, queue workqueue.TypedRateLimitingInterface[client.ObjectKey]) error {
	for {
		key, shutdown := queue.Get()
		if shutdown {
			return nil
		}
		attempt, cancel := context.WithTimeout(ctx, 20*time.Second)
		err := s.reconcileCredentials(attempt, key)
		cancel()
		if err != nil && ctx.Err() == nil {
			s.log.WarnContext(ctx, "server credential reconciliation will retry", "server", key.Name, "error", err)
			queue.AddRateLimited(key)
		} else {
			queue.Forget(key)
		}
		queue.Done(key)
	}
}

func (s *Service) rescanCredentials(ctx context.Context) error {
	var servers api.MinecraftServerList
	if err := s.catalog.List(ctx, &servers, client.InNamespace(s.config.Namespace)); err != nil {
		return err
	}
	for i := range servers.Items {
		cr := &servers.Items[i]
		auth := s.credentials.nats
		if auth != nil && s.credentialRole(cr) == "" && cr.Spec.Persistence.Mode != api.PersistenceSnapshot &&
			!slices.Contains(cr.Finalizers, iamCleanup) && s.cachedNATSCredentialCurrent(ctx, auth, cr) {
			continue
		}
		s.enqueueCredentials(cr)
	}
	return nil
}

func (s *Service) reconcileCredentials(ctx context.Context, key client.ObjectKey) error {
	var cr api.MinecraftServer
	if err := s.kube.Get(ctx, key, &cr); err != nil {
		return client.IgnoreNotFound(err)
	}
	if cr.UID == "" || cr.Name != cr.Spec.ServerID || !validLabel(cr.Name) {
		return errors.New("invalid MinecraftServer identity for credential issuance")
	}
	issuer := s.credentials.snapshots
	revoker, _ := issuer.(snapshotRevoker)
	cleanup := slices.Contains(cr.Finalizers, iamCleanup)
	if cleanup && (revoker == nil || revoker.provider() != cr.Annotations[issuerAnnotation]) {
		return errors.New("restore the original snapshot issuer configuration to reconcile credentials")
	}
	if !cr.DeletionTimestamp.IsZero() {
		if !cleanup {
			return nil
		}
		// Foreground deletion allows the runtime to finish before revoking its writer.
		if slices.Contains(cr.Finalizers, metav1.FinalizerDeleteDependents) {
			if running, err := s.hasPod(ctx, &cr); err != nil {
				return err
			} else if running {
				return errors.New("waiting for the snapshot pod to terminate before revocation")
			}
		}
		if err := revoker.Revoke(ctx, &cr, recordedSnapshot(&cr)); err != nil {
			return err
		}
		return s.patchServer(ctx, &cr, func() {
			cr.Finalizers = slices.DeleteFunc(cr.Finalizers, func(value string) bool { return value == iamCleanup })
			for _, name := range []string{issuerAnnotation, storageAnnotation, keyAnnotation} {
				delete(cr.Annotations, name)
			}
		})
	}

	previousGeneration := strconv.FormatInt(tokenGenerationOf(&cr), 10)
	var tokenErr error
	if role := s.credentialRole(&cr); role != "" && len(s.credentials.key) != 0 {
		tokenErr = s.reconcileToken(ctx, &cr, role)
	}
	var failures []error
	failures = append(failures, tokenErr)
	if auth := s.credentials.nats; auth != nil && tokenErr == nil && !s.cachedNATSCredentialCurrent(ctx, auth, &cr) {
		generation := strconv.FormatInt(tokenGenerationOf(&cr), 10)
		failures = append(failures, s.ensureCredentialSecret(ctx, &cr, workload.NATSSecretPrefix+cr.Name, []string{workload.NATSURLKey},
			func(current credentialState) (credentialState, error) {
				raw := current.data[workload.NATSURLKey]
				previous := current.annotations[tokenGeneration]
				if previous == "" {
					previous = previousGeneration
				}
				if previous != generation {
					raw = nil
				}
				return credentialState{
					data:        map[string][]byte{workload.NATSURLKey: auth.issueURL(cr.Name, raw)},
					labels:      map[string]string{NATSWorkloadSecretLabel: "true"},
					annotations: map[string]string{tokenGeneration: generation},
				}, nil
			}))
	}
	if cr.Spec.Persistence.Mode == api.PersistenceSnapshot && issuer != nil {
		failures = append(failures, s.reconcileSnapshotWriter(ctx, &cr, issuer, revoker, cleanup))
	}
	return errors.Join(failures...)
}

func (s *Service) cachedNATSCredentialCurrent(ctx context.Context, auth *NATSAuth, cr *api.MinecraftServer) bool {
	key := client.ObjectKey{Namespace: cr.Namespace, Name: workload.NATSSecretPrefix + cr.Name}
	var secret core.Secret
	err := s.catalog.Get(ctx, key, &secret)
	return err == nil && validNATSSecret(cr, &secret) && auth.password(cr.Name, secret.Data[workload.NATSURLKey]) != ""
}

// reconcileToken keeps one unexpired token for the workload's current
// revocation generation in its Secret. A token is renewed in place before it
// expires. A new generation replaces a token this issuer cannot vouch for, and
// the token a hibernated world's last pod started with.
func (s *Service) reconcileToken(ctx context.Context, cr *api.MinecraftServer, role string) error {
	now, ttl := s.now(), s.credentials.tokenTTL
	subject, public := "server:"+cr.Name, s.credentials.key.Public().(ed25519.PublicKey)
	current := tokenGenerationOf(cr)
	hibernated := cr.Status.Phase == api.PhaseHibernated
	generation, previousUntil := current, ""
	err := s.ensureCredentialSecret(ctx, cr, workload.TokenSecretPrefix+cr.Name, []string{lobbyToken},
		func(stored credentialState) (credentialState, error) {
			claims, err := platform.VerifyToken(public, string(stored.data[lobbyToken]), now)
			bound := err == nil && claims.Role == role && claims.Subject == subject && claims.ServerUID == string(cr.UID)
			mounted := stored.annotations[tokenMounted] != "false"
			sign := true
			switch {
			case bound && claims.ExpiresAt != 0 && claims.Generation == current+1:
				// An earlier attempt stored this token before promoting its generation.
				generation, previousUntil, sign = current+1, stored.annotations[tokenPreviousUntil], false
			case bound && claims.ExpiresAt != 0 && claims.Generation == current && current > 0:
				if hibernated && mounted {
					// No pod is left: retire the token the last pod started with.
					generation, previousUntil = current+1, now.Add(tokenRotationGrace).UTC().Format(time.RFC3339)
				} else {
					// Renew at half-life, or at once when the lifetime was shortened.
					remaining := time.Unix(claims.ExpiresAt, 0).Sub(now)
					sign = remaining < ttl/2 || remaining > ttl
				}
			case bound && claims.Generation == 0 && current == 0:
				// A token from before generations may still be held by a running
				// pod that cannot reload it, so it expires like a fresh one.
				generation, previousUntil = 1, now.Add(ttl).UTC().Format(time.RFC3339)
			default:
				// Missing, replaced or foreign content revokes what was issued before.
				generation = current + 1
			}
			desired := credentialState{data: stored.data, annotations: map[string]string{
				tokenGeneration: strconv.FormatInt(generation, 10), tokenPreviousUntil: previousUntil,
				tokenMounted: strconv.FormatBool(!hibernated),
			}}
			if sign {
				token, err := platform.SignToken(s.credentials.key, platform.Claims{
					Subject: subject, Role: role, ServerUID: string(cr.UID), Generation: generation,
					IssuedAt: now.Unix(), ExpiresAt: now.Add(ttl).Unix(),
				})
				if err != nil {
					return credentialState{}, err
				}
				desired.data = map[string][]byte{lobbyToken: []byte(token)}
			}
			return desired, nil
		})
	if err != nil || generation == current {
		return err
	}
	// The stored token only becomes valid once the server names its generation.
	return s.patchServer(ctx, cr, func() {
		cr.Annotations[tokenGeneration] = strconv.FormatInt(generation, 10)
		if previousUntil == "" {
			delete(cr.Annotations, tokenPreviousUntil)
		} else {
			cr.Annotations[tokenPreviousUntil] = previousUntil
		}
	})
}

// reconcileSnapshotWriter issues the world's storage writer and records what
// was issued on the MinecraftServer before Kubernetes stores the key.
func (s *Service) reconcileSnapshotWriter(ctx context.Context, cr *api.MinecraftServer, issuer SnapshotCredentialIssuer,
	revoker snapshotRevoker, cleanup bool,
) error {
	name := "nexus-snapshot-" + cr.Name
	if revoker == nil {
		return s.ensureCredentialSecret(ctx, cr, name, []string{accessKey, secretKey},
			func(credentialState) (credentialState, error) {
				issued, err := issuer.Issue(ctx, cr)
				return snapshotState(issued, "shared", ""), err
			})
	}
	provider, storage := revoker.provider(), revoker.storage()
	if !cleanup {
		// The finalizer and revocation target exist before the provider creates anything.
		err := s.patchServer(ctx, cr, func() {
			cr.Finalizers = append(cr.Finalizers, iamCleanup)
			cr.Annotations[issuerAnnotation], cr.Annotations[storageAnnotation] = provider, storage
		})
		if err != nil {
			return err
		}
	}
	recorded := recordedSnapshot(cr)
	moved := recorded.Storage != "" && recorded.Storage != storage
	if moved {
		// A running pod still saves to the original storage with the original key.
		if running, err := s.hasPod(ctx, cr); err != nil || running {
			return err
		}
	}
	revision := ""
	refresher, _ := issuer.(snapshotPolicyRefresher)
	if refresher != nil {
		revision = refresher.policyRevision()
	}
	return s.ensureCredentialSecret(ctx, cr, name, []string{accessKey, secretKey},
		func(stored credentialState) (credentialState, error) {
			id := string(stored.data[accessKey])
			complete := id != "" && len(stored.data[secretKey]) > 0 && stored.annotations[issuerAnnotation] == provider
			if complete && !moved && (recorded.Storage == "" || recorded.KeyID == id) {
				if recorded.Storage == "" || recorded.KeyID == "" {
					// Credentials from before the record keep their writer and gain one.
					if err := s.recordSnapshot(ctx, cr, issuedSnapshot{Storage: storage, KeyID: id}); err != nil {
						return credentialState{}, err
					}
				}
				if refresher != nil && stored.annotations[policyAnnotation] != revision {
					if err := refresher.RefreshPolicy(ctx, cr); err != nil {
						return credentialState{}, err
					}
				}
				return credentialState{data: stored.data, annotations: map[string]string{
					issuerAnnotation: provider, policyAnnotation: revision,
				}}, nil
			}
			if moved {
				// Revoke against the original storage before issuing for the new one.
				if err := revoker.Revoke(ctx, cr, recorded); err != nil {
					return credentialState{}, err
				}
			}
			if recorded.Storage != storage || recorded.KeyID != "" {
				if err := s.recordSnapshot(ctx, cr, issuedSnapshot{Storage: storage}); err != nil {
					return credentialState{}, err
				}
			}
			issued, err := issuer.Issue(ctx, cr)
			if err != nil {
				return credentialState{}, err
			}
			if err := s.recordSnapshot(ctx, cr, issuedSnapshot{Storage: storage, KeyID: issued.AccessKeyID}); err != nil {
				return credentialState{}, err
			}
			return snapshotState(issued, provider, revision), nil
		})
}

func snapshotState(issued SnapshotCredentials, provider, revision string) credentialState {
	return credentialState{
		data:        map[string][]byte{accessKey: []byte(issued.AccessKeyID), secretKey: []byte(issued.SecretAccessKey)},
		annotations: map[string]string{issuerAnnotation: provider, policyAnnotation: revision},
	}
}

func recordedSnapshot(cr *api.MinecraftServer) issuedSnapshot {
	return issuedSnapshot{Storage: cr.Annotations[storageAnnotation], KeyID: cr.Annotations[keyAnnotation]}
}

func (s *Service) recordSnapshot(ctx context.Context, cr *api.MinecraftServer, issued issuedSnapshot) error {
	return s.patchServer(ctx, cr, func() {
		cr.Annotations[storageAnnotation] = issued.Storage
		if issued.KeyID == "" {
			delete(cr.Annotations, keyAnnotation)
		} else {
			cr.Annotations[keyAnnotation] = issued.KeyID
		}
	})
}

// hasPod reports whether the server's runtime pod still exists.
func (s *Service) hasPod(ctx context.Context, cr *api.MinecraftServer) (bool, error) {
	var pod core.Pod
	err := s.kube.Get(ctx, client.ObjectKeyFromObject(cr), &pod)
	if kerrors.IsNotFound(err) {
		return false, nil
	}
	return err == nil && metav1.IsControlledBy(&pod, cr), err
}

// patchServer applies a metadata change and keeps cr current. Finalizer edits
// replace the whole list, so they carry an optimistic lock.
func (s *Service) patchServer(ctx context.Context, cr *api.MinecraftServer, mutate func()) error {
	before := cr.DeepCopy()
	if cr.Annotations == nil {
		cr.Annotations = make(map[string]string)
	}
	mutate()
	patch := client.MergeFrom(before)
	if !slices.Equal(before.Finalizers, cr.Finalizers) {
		patch = client.MergeFromWithOptions(before, client.MergeFromWithOptimisticLock{})
	}
	return s.kube.Patch(ctx, cr, patch)
}

// credentialState is the issued part of a credential Secret: its data keys and
// the annotations describing them. An empty annotation value removes it.
type credentialState struct {
	data        map[string][]byte
	annotations map[string]string
	labels      map[string]string
}

// ensureCredentialSecret stores what issue returns in a Secret owned by the
// server. issue receives the stored state and may return it unchanged.
func (s *Service) ensureCredentialSecret(ctx context.Context, owner *api.MinecraftServer, name string, keys []string,
	issue func(credentialState) (credentialState, error),
) error {
	key := client.ObjectKey{Namespace: owner.Namespace, Name: name}
	var secret core.Secret
	err := s.kube.Get(ctx, key, &secret)
	create := kerrors.IsNotFound(err)
	switch {
	case create:
		secret = core.Secret{ObjectMeta: metav1.ObjectMeta{
			Name: key.Name, Namespace: key.Namespace,
			OwnerReferences: []metav1.OwnerReference{{
				APIVersion: api.GroupVersion.String(), Kind: "MinecraftServer", Name: owner.Name, UID: owner.UID,
			}},
		}}
	case err != nil:
		return err
	case !ownedCredential(&secret, owner):
		return fmt.Errorf("credential Secret %s has a different owner", key.Name)
	}

	desired, err := issue(credentialState{data: secret.Data, annotations: secret.Annotations})
	if err != nil {
		return err
	}
	before := secret.DeepCopy()
	if secret.Data == nil {
		secret.Data = make(map[string][]byte)
	}
	if secret.Annotations == nil {
		secret.Annotations = make(map[string]string)
	}
	for _, key := range keys {
		if len(desired.data[key]) == 0 {
			return fmt.Errorf("credential issuer returned an empty %s", key)
		}
		secret.Data[key] = desired.data[key]
	}
	for name, value := range desired.annotations {
		if value == "" {
			delete(secret.Annotations, name)
		} else {
			secret.Annotations[name] = value
		}
	}
	if len(desired.labels) != 0 {
		if secret.Labels == nil {
			secret.Labels = make(map[string]string)
		}
		maps.Copy(secret.Labels, desired.labels)
	}
	if create {
		return s.kube.Create(ctx, &secret)
	}
	if maps.EqualFunc(before.Data, secret.Data, bytes.Equal) && maps.Equal(before.Annotations, secret.Annotations) &&
		maps.Equal(before.Labels, secret.Labels) {
		return nil
	}
	return s.kube.Patch(ctx, &secret, client.MergeFromWithOptions(before, client.MergeFromWithOptimisticLock{}))
}

func ownedCredential(secret *core.Secret, owner *api.MinecraftServer) bool {
	return slices.ContainsFunc(secret.OwnerReferences, func(ref metav1.OwnerReference) bool {
		return ref.APIVersion == api.GroupVersion.String() && ref.Kind == "MinecraftServer" &&
			ref.Name == owner.Name && ref.UID == owner.UID
	})
}

// credentialRole returns the token role issued to the server's workload, if any.
func (s *Service) credentialRole(cr *api.MinecraftServer) string {
	if officialPersistentRealm(cr) {
		return "server"
	}
	return workload.ControlTokenRole(cr.Spec.Kind, cr.Spec.OwnerUUID, s.config.PaperModeration)
}

func tokenGenerationOf(cr *api.MinecraftServer) int64 {
	generation, err := strconv.ParseInt(cr.Annotations[tokenGeneration], 10, 64)
	if err != nil || generation < 0 {
		return 0
	}
	return generation
}

// isCurrentServerCredential reports whether a server-bound token still speaks
// for a live workload: the same MinecraftServer incarnation, a pod that can
// hold it, and a revocation generation that has not been retired.
func (s *Service) isCurrentServerCredential(ctx context.Context, claims platform.Claims) bool {
	_, valid := s.currentWorkload(ctx, claims)
	return valid
}

func (s *Service) currentWorkload(ctx context.Context, claims platform.Claims) (api.ServerKind, bool) {
	cr, valid := s.currentWorkloadServer(ctx, claims)
	if cr == nil {
		return "", valid
	}
	return cr.Spec.Kind, valid
}

func (s *Service) currentWorkloadServer(ctx context.Context, claims platform.Claims) (*api.MinecraftServer, bool) {
	id, ok := strings.CutPrefix(claims.Subject, "server:")
	if !ok || !validLabel(id) {
		return nil, false
	}
	var cr api.MinecraftServer
	key := client.ObjectKey{Namespace: s.config.Namespace, Name: id}
	lookup := s.catalog.Get(ctx, key, &cr)
	if s.unboundWorkloadToken(lookup) {
		return nil, true
	}
	if lookup != nil || claims.ServerUID == "" || s.credentialRole(&cr) != claims.Role ||
		!cr.DeletionTimestamp.IsZero() || string(cr.UID) != claims.ServerUID {
		return nil, false
	}
	switch cr.Status.Phase {
	case api.PhaseHibernated, api.PhaseTerminated:
		return nil, false
	}
	current := tokenGenerationOf(&cr)
	switch {
	case current == 0:
		// Issuance has not adopted this server yet: only pre-generation tokens exist.
		return &cr, claims.Generation == 0
	case claims.Generation == current:
		return &cr, claims.ExpiresAt != 0
	case claims.Generation == current-1:
		until, err := time.Parse(time.RFC3339, cr.Annotations[tokenPreviousUntil])
		return &cr, err == nil && s.now().Before(until)
	default:
		return nil, false
	}
}

func officialPersistentRealm(cr *api.MinecraftServer) bool {
	return cr != nil && cr.Spec.Kind == api.KindPersistent && cr.Spec.OwnerUUID == "" &&
		cr.Annotations[managedAnnotation] == "true" && cr.Annotations[workload.OfficialRealmAnnotation] != ""
}

func isGameReadWorkload(cr *api.MinecraftServer) bool {
	return cr != nil && (workload.IsGameServer(cr.Spec.Kind) || officialPersistentRealm(cr))
}

// GameReadWorkload validates a bound lobby, game server or official realm.
// Group identity comes from the CR, never from the caller's request.
func (s *Service) GameReadWorkload(ctx context.Context, claims platform.Claims) (game, group string, allowed bool) {
	cr, valid := s.currentWorkloadServer(ctx, claims)
	if !valid || cr == nil {
		return "", "", false
	}
	if cr.Spec.Kind == api.KindLobby {
		return "", "", true
	}
	if !s.config.GameServerReads || !isGameReadWorkload(cr) {
		return "", "", false
	}
	switch {
	case cr.Spec.Kind == api.KindMinigame && cr.Spec.Fleet != "":
		group = "fleet:" + cr.Spec.Fleet
	case cr.Spec.Kind == api.KindMinigame && cr.Spec.TemplateRef != "":
		group = "template:" + cr.Spec.TemplateRef
	case cr.Spec.Kind == api.KindCustomGame && cr.Spec.OwnerUUID != "" && cr.Spec.TemplateRef != "":
		group = "custom:" + cr.Spec.OwnerUUID + ":" + cr.Spec.TemplateRef
	case officialPersistentRealm(cr):
		group = "realm:" + cr.Name
	}
	return cr.Spec.GameType, group, true
}

// CurrentWorkload verifies the MinecraftServer incarnation and revocation
// generation of an authenticated workload.
func (s *Service) CurrentWorkload(ctx context.Context, claims platform.Claims) bool {
	return s.isCurrentServerCredential(ctx, claims)
}

// PlayerOnWorkload confirms the proxy's fresh player location matches the
// authenticated workload's server ID.
func (s *Service) PlayerOnWorkload(claims platform.Claims, player string) bool {
	id, ok := strings.CutPrefix(claims.Subject, "server:")
	return ok && validLabel(id) && s.bus != nil && s.bus.PlayerServer(player) == id
}

// IsCurrentWebLinkIssuer validates the backing workload for a bound lobby credential.
func (s *Service) IsCurrentWebLinkIssuer(ctx context.Context, claims platform.Claims) bool {
	return claims.Role == "lobby" && s.isCurrentServerCredential(ctx, claims)
}
