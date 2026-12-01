package controlplane

import (
	"bytes"
	"context"
	"crypto/ed25519"
	"errors"
	"fmt"
	"slices"
	"strings"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/InfinityZ25/nexus/services/internal/platform"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/client-go/util/workqueue"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

const (
	accessKey        = "AWS_ACCESS_KEY_ID"
	secretKey        = "AWS_SECRET_ACCESS_KEY"
	lobbyToken       = "NEXUS_TOKEN"
	iamCleanup       = "nexus.jcedeno.us/snapshot-credentials"
	issuerAnnotation = "nexus.jcedeno.us/snapshot-issuer"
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

type snapshotRevoker interface {
	provider() string
	Revoke(context.Context, *api.MinecraftServer) error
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
	queue     workqueue.TypedRateLimitingInterface[client.ObjectKey]
}

// UseCredentialIssuance enables lobby token signing and snapshot credential issuance.
// Call it before starting the server informer or service workers.
func (s *Service) UseCredentialIssuance(key ed25519.PrivateKey, snapshots SnapshotCredentialIssuer) {
	s.credentials = &serverCredentials{
		key: key, snapshots: snapshots,
		queue: workqueue.NewTypedRateLimitingQueue(workqueue.DefaultTypedControllerRateLimiter[client.ObjectKey]()),
	}
}

func (s *Service) enqueueCredentials(cr *api.MinecraftServer) {
	if s.credentials != nil && (credentialRole(cr) != "" || cr.Spec.Persistence.Mode == api.PersistenceSnapshot ||
		slices.Contains(cr.Finalizers, iamCleanup)) {
		s.credentials.queue.Add(client.ObjectKeyFromObject(cr))
	}
}

func (s *Service) runCredentialWorker(ctx context.Context) error {
	queue := s.credentials.queue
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
		s.enqueueCredentials(&servers.Items[i])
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
			var pod core.Pod
			if err := s.kube.Get(ctx, key, &pod); err == nil && metav1.IsControlledBy(&pod, &cr) {
				return errors.New("waiting for the snapshot pod to terminate before revocation")
			} else if err != nil && !kerrors.IsNotFound(err) {
				return err
			}
		}
		if err := revoker.Revoke(ctx, &cr); err != nil {
			return err
		}
		return s.setCredentialFinalizer(ctx, &cr, "")
	}

	var failures []error
	if role := credentialRole(&cr); role != "" && len(s.credentials.key) != 0 {
		failures = append(failures, s.ensureCredentialSecret(ctx, &cr, "nexus-token-", "", []string{lobbyToken},
			func(current map[string][]byte) (map[string][]byte, error) {
				subject := "server:" + cr.Name
				public := s.credentials.key.Public().(ed25519.PublicKey)
				claims, err := platform.VerifyToken(public, string(current[lobbyToken]), s.now())
				if err == nil && claims.Role == role && claims.Subject == subject && claims.ServerUID == string(cr.UID) {
					return current, nil
				}
				token, err := platform.SignToken(s.credentials.key, platform.Claims{
					Subject: subject, Role: role, ServerUID: string(cr.UID), IssuedAt: s.now().Unix(),
				})
				return map[string][]byte{lobbyToken: []byte(token)}, err
			}))
	}
	if cr.Spec.Persistence.Mode == api.PersistenceSnapshot && issuer != nil {
		provider := "shared"
		if revoker != nil {
			provider = revoker.provider()
			if !cleanup {
				if err := s.setCredentialFinalizer(ctx, &cr, provider); err != nil {
					return errors.Join(append(failures, err)...)
				}
			}
		}
		failures = append(failures, s.ensureCredentialSecret(ctx, &cr, "nexus-snapshot-", provider, []string{accessKey, secretKey},
			func(current map[string][]byte) (map[string][]byte, error) {
				if revoker != nil && len(current[accessKey]) > 0 && len(current[secretKey]) > 0 {
					return current, nil
				}
				issued, err := issuer.Issue(ctx, &cr)
				return map[string][]byte{accessKey: []byte(issued.AccessKeyID), secretKey: []byte(issued.SecretAccessKey)}, err
			}))
	}
	return errors.Join(failures...)
}

func (s *Service) setCredentialFinalizer(ctx context.Context, cr *api.MinecraftServer, provider string) error {
	before := cr.DeepCopy()
	if provider != "" {
		cr.Finalizers = append(cr.Finalizers, iamCleanup)
		if cr.Annotations == nil {
			cr.Annotations = make(map[string]string)
		}
		cr.Annotations[issuerAnnotation] = provider
	} else {
		cr.Finalizers = slices.DeleteFunc(cr.Finalizers, func(value string) bool { return value == iamCleanup })
		delete(cr.Annotations, issuerAnnotation)
	}
	return s.kube.Patch(ctx, cr, client.MergeFromWithOptions(before, client.MergeFromWithOptimisticLock{}))
}

func (s *Service) ensureCredentialSecret(ctx context.Context, owner *api.MinecraftServer, prefix, provider string, keys []string,
	issue func(map[string][]byte) (map[string][]byte, error),
) error {
	key := client.ObjectKey{Namespace: owner.Namespace, Name: prefix + owner.Name}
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
	case !slices.ContainsFunc(secret.OwnerReferences, func(ref metav1.OwnerReference) bool {
		return ref.APIVersion == api.GroupVersion.String() && ref.Kind == "MinecraftServer" &&
			ref.Name == owner.Name && ref.UID == owner.UID
	}):
		return fmt.Errorf("credential Secret %s has a different owner", key.Name)
	}

	current := secret.Data
	markerChanged := provider != "" && secret.Annotations[issuerAnnotation] != provider
	if markerChanged {
		current = nil
	}
	data, err := issue(current)
	if err != nil {
		return err
	}
	changed := markerChanged
	for _, key := range keys {
		if len(data[key]) == 0 {
			return fmt.Errorf("credential issuer returned an empty %s", key)
		}
		changed = changed || !bytes.Equal(secret.Data[key], data[key])
	}
	if create {
		secret.Data = data
		if provider != "" {
			secret.Annotations = map[string]string{issuerAnnotation: provider}
		}
		return s.kube.Create(ctx, &secret)
	}
	if changed {
		before := secret.DeepCopy()
		if markerChanged {
			if secret.Annotations == nil {
				secret.Annotations = make(map[string]string)
			}
			secret.Annotations[issuerAnnotation] = provider
		}
		if secret.Data == nil {
			secret.Data = make(map[string][]byte)
		}
		for _, key := range keys {
			secret.Data[key] = data[key]
		}
		return s.kube.Patch(ctx, &secret, client.MergeFromWithOptions(before, client.MergeFromWithOptimisticLock{}))
	}
	return nil
}

func credentialRole(cr *api.MinecraftServer) string {
	switch {
	case cr.Spec.Kind == api.KindLobby:
		return "lobby"
	case cr.Spec.Kind == api.KindPersistent && cr.Spec.OwnerUUID != "":
		return "server"
	default:
		return ""
	}
}

func (s *Service) isCurrentServerCredential(ctx context.Context, claims platform.Claims) bool {
	id := strings.TrimPrefix(claims.Subject, "server:")
	if !strings.HasPrefix(claims.Subject, "server:") || !validLabel(id) {
		return false
	}
	var cr api.MinecraftServer
	key := client.ObjectKey{Namespace: s.config.Namespace, Name: id}
	return s.catalog.Get(ctx, key, &cr) == nil && credentialRole(&cr) == claims.Role &&
		cr.DeletionTimestamp.IsZero() && string(cr.UID) == claims.ServerUID
}

// IsCurrentWebLinkIssuer validates the backing workload for a bound lobby credential.
func (s *Service) IsCurrentWebLinkIssuer(ctx context.Context, claims platform.Claims) bool {
	return claims.Role == "lobby" && s.isCurrentServerCredential(ctx, claims)
}
