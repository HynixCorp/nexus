package controlplane

import (
	"testing"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/google/uuid"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func TestTemplateDefaultVisibility(t *testing.T) {
	t.Parallel()
	custom := &api.ServerTemplate{
		ObjectMeta: metav1.ObjectMeta{Name: "arena-custom", Namespace: "nexus"},
		Spec: api.ServerTemplateSpec{
			DisplayName: "Custom Arena", Kind: api.KindCustomGame, GameType: "arena",
			PlayerCreatable: true, Image: "nexus:dev", MaxPlayers: 8, MemoryMB: 1024,
			DefaultVisibility: "Private",
		},
	}
	s, _ := testService(t, custom)

	for _, tc := range []struct {
		name      string
		template  string
		requested v1.Visibility
		want      v1.Visibility
	}{
		{"template default applies", "arena-custom", v1.Visibility_VISIBILITY_UNSPECIFIED, v1.Visibility_VISIBILITY_PRIVATE},
		{"explicit choice wins", "arena-custom", v1.Visibility_VISIBILITY_PUBLIC, v1.Visibility_VISIBILITY_PUBLIC},
		{"no template default stays unlisted", "survival", v1.Visibility_VISIBILITY_UNSPECIFIED, v1.Visibility_VISIBILITY_UNLISTED},
	} {
		t.Run(tc.name, func(t *testing.T) {
			reply, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
				TemplateId: tc.template, ActorUuid: uuid.NewString(), DisplayName: tc.name, Visibility: tc.requested,
			}))
			must(t, err)
			if got := reply.Msg.Server.Visibility; got != tc.want {
				t.Fatalf("visibility = %v, want %v", got, tc.want)
			}
		})
	}

	_, err := s.CreateServer(lobby(t), connect.NewRequest(&v1.CreateServerRequest{
		TemplateId: "arena-custom", ActorUuid: uuid.NewString(), DisplayName: "bad", Visibility: v1.Visibility(99),
	}))
	code(t, err, connect.CodeInvalidArgument)

	listed, err := s.ListTemplates(lobby(t), connect.NewRequest(&v1.ListTemplatesRequest{}))
	must(t, err)
	for _, template := range listed.Msg.Templates {
		if template.Id == "arena-custom" && template.DefaultVisibility != v1.Visibility_VISIBILITY_PRIVATE {
			t.Fatalf("ListTemplates default visibility = %v", template.DefaultVisibility)
		}
	}
}
