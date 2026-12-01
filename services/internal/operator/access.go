package operator

import (
	"context"
	"fmt"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	rbac "k8s.io/api/rbac/v1"
	"k8s.io/apimachinery/pkg/api/equality"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	meta "k8s.io/apimachinery/pkg/apis/meta/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

func ensureAccess(ctx context.Context, c client.Client, s *api.MinecraftServer) error {
	name := agentName(s.Name)
	m := meta.ObjectMeta{Name: name, Namespace: s.Namespace, OwnerReferences: owner(s, "MinecraftServer")}
	role := &rbac.Role{ObjectMeta: m, Rules: []rbac.PolicyRule{{APIGroups: []string{api.GroupVersion.Group}, Resources: []string{"minecraftservers"}, ResourceNames: []string{s.Name}, Verbs: []string{"get", "watch", "patch"}}}}
	binding := &rbac.RoleBinding{ObjectMeta: m, RoleRef: rbac.RoleRef{APIGroup: rbac.GroupName, Kind: "Role", Name: name}, Subjects: []rbac.Subject{{Kind: rbac.ServiceAccountKind, Name: name, Namespace: s.Namespace}}}
	for _, want := range []client.Object{&core.ServiceAccount{ObjectMeta: m}, role, binding} {
		got := want.DeepCopyObject().(client.Object)
		err := c.Get(ctx, client.ObjectKeyFromObject(want), got)
		if kerrors.IsNotFound(err) {
			if err := c.Create(ctx, want); err != nil {
				return err
			}
			continue
		}
		if err != nil {
			return err
		}
		if !meta.IsControlledBy(got, s) {
			return fmt.Errorf("%T %s already exists with a different owner", got, name)
		}
		switch obj := got.(type) {
		case *rbac.Role:
			if !equality.Semantic.DeepEqual(obj.Rules, role.Rules) {
				obj.Rules = role.Rules
				if err := c.Update(ctx, obj); err != nil {
					return err
				}
			}
		case *rbac.RoleBinding:
			if obj.RoleRef != binding.RoleRef {
				// roleRef is immutable. Re-establish the binding before allowing the pod to proceed.
				if err := c.Delete(ctx, obj, client.Preconditions{UID: &obj.UID, ResourceVersion: &obj.ResourceVersion}); err != nil {
					return err
				}
				return c.Create(ctx, binding)
			}
			if !equality.Semantic.DeepEqual(obj.Subjects, binding.Subjects) {
				obj.Subjects = binding.Subjects
				if err := c.Update(ctx, obj); err != nil {
					return err
				}
			}
		}
	}
	return nil
}
