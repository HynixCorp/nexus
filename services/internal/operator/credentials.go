package operator

import (
	"fmt"
	"slices"
	"strconv"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/InfinityZ25/nexus/services/internal/platform/workload"
	core "k8s.io/api/core/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/api/meta"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	ctrl "sigs.k8s.io/controller-runtime"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// The issuer observes MinecraftServers independently. Check Secret keys using
// an uncached GET so the operator does not maintain a cache of namespace Secrets.
func (x *serverRun) awaitCredentials(p *core.Pod) (bool, ctrl.Result, error) {
	reader := x.Reader
	if reader == nil {
		reader = x.Client
	}
	checked := false
	for _, e := range p.Spec.Containers[0].Env {
		key := e.Name
		writer := key == "AWS_ACCESS_KEY_ID"
		// A per-server broker Secret must belong to this server incarnation.
		broker := key == workload.NATSURLKey && x.PodConfig.PerServerNATS
		if (!writer && !broker && key != "NEXUS_TOKEN") || e.ValueFrom == nil || e.ValueFrom.SecretKeyRef == nil {
			continue
		}
		checked = true
		name := e.ValueFrom.SecretKeyRef.Name
		secret := &core.Secret{}
		err := reader.Get(x.ctx, client.ObjectKey{Name: name, Namespace: p.Namespace}, secret)
		if err != nil && !kerrors.IsNotFound(err) {
			return true, ctrl.Result{}, err
		}
		foreignOwner := slices.ContainsFunc(secret.OwnerReferences, func(ref metav1.OwnerReference) bool {
			return ref.Kind == "MinecraftServer" && (ref.Name != x.server.Name || ref.UID != x.server.UID)
		})
		owned := slices.ContainsFunc(secret.OwnerReferences, func(ref metav1.OwnerReference) bool {
			return ref.APIVersion == api.GroupVersion.String() && ref.Kind == "MinecraftServer" &&
				ref.Name == x.server.Name && ref.UID == x.server.UID
		})
		generationReady := true
		if broker {
			generation, err := strconv.ParseInt(x.server.Annotations[workload.TokenGenerationAnnotation], 10, 64)
			if err != nil {
				generation = 0
			}
			generationReady = secret.Annotations[workload.TokenGenerationAnnotation] == strconv.FormatInt(max(0, generation), 10)
		}
		if secret.DeletionTimestamp == nil && !foreignOwner && (!broker || owned && generationReady) &&
			len(secret.Data[key]) > 0 && (!writer || len(secret.Data["AWS_SECRET_ACCESS_KEY"]) > 0) {
			continue
		}
		msg := fmt.Sprintf("waiting for workload Secret %s", name)
		if foreignOwner {
			msg += " (belongs to another server incarnation)"
		} else if err == nil && !generationReady {
			msg += " (waiting for current token generation)"
		}
		setCondition(&x.status.Conditions, "CredentialsReady", false, "AwaitingIssuer", msg, x.server.Generation, x.now)
		since := meta.FindStatusCondition(x.status.Conditions, "CredentialsReady").LastTransitionTime
		timeout := since.Add(x.PodConfig.CredentialWait)
		if !x.now.Before(timeout) && writer {
			prior := meta.FindStatusCondition(x.server.Status.Conditions, "CredentialsReady")
			if x.Events != nil && (prior == nil || prior.Reason != "IssuerDelayed") {
				x.Events.Eventf(x.server, nil, core.EventTypeWarning, "SnapshotCredentialsMissing", "Launch", "%s", msg)
			}
			setCondition(&x.status.Conditions, "CredentialsReady", false, "IssuerDelayed", msg, x.server.Generation, x.now)
		}
		if !x.now.Before(timeout) && broker {
			// The pod cannot report without its broker login, so it stays Pending.
			prior := meta.FindStatusCondition(x.server.Status.Conditions, "CredentialsReady")
			if x.Events != nil && (prior == nil || prior.Reason != "IssuerDelayed") {
				x.Events.Eventf(x.server, nil, core.EventTypeWarning, "BrokerCredentialsMissing", "Launch", "%s", msg)
			}
			setCondition(&x.status.Conditions, "CredentialsReady", false, "IssuerDelayed", msg, x.server.Generation, x.now)
		}
		if !x.now.Before(timeout) && !writer && !broker {
			p.Spec.Containers[0].Env = slices.DeleteFunc(p.Spec.Containers[0].Env, func(v core.EnvVar) bool { return v.Name == "NEXUS_TOKEN" })
			if x.Events != nil {
				x.Events.Eventf(x.server, nil, core.EventTypeWarning, "ControlTokenMissing", "Launch", "%s; starting without a control-plane token", msg)
			}
			return false, ctrl.Result{}, nil
		}
		res, err := x.report(api.PhasePending, msg, 3*time.Second)
		return true, res, err
	}
	if checked {
		setCondition(&x.status.Conditions, "CredentialsReady", true, "Issued", "workload credentials issued", x.server.Generation, x.now)
	}
	return false, ctrl.Result{}, nil
}
