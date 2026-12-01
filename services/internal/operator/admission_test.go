package operator

import (
	"bytes"
	"os"
	"strings"
	"testing"
	"text/template"

	"github.com/google/cel-go/cel"
	admission "k8s.io/api/admissionregistration/v1"
	"k8s.io/apimachinery/pkg/apis/meta/v1/unstructured"
	"sigs.k8s.io/yaml"
)

// Evaluate the actual chart rules with the dynamic maps Kubernetes supplies for CRDs.
func TestAgentAdmission(t *testing.T) {
	raw, err := os.ReadFile("../../../deploy/helm/nexus/templates/admission-policy.yaml")
	if err != nil {
		t.Fatal(err)
	}
	chart, err := template.New("policy").Funcs(template.FuncMap{"include": func(string, any) string { return "test" }}).Parse(string(raw))
	if err != nil {
		t.Fatal(err)
	}
	var rendered bytes.Buffer
	if err := chart.Execute(&rendered, map[string]any{"Release": map[string]any{"Namespace": "games"}}); err != nil {
		t.Fatal(err)
	}
	docs := strings.Split(rendered.String(), "\n---\n")
	if len(docs) != 2 {
		t.Fatal("missing policy binding")
	}
	var policy admission.ValidatingAdmissionPolicy
	var binding admission.ValidatingAdmissionPolicyBinding
	if err := yaml.UnmarshalStrict([]byte(docs[0]), &policy); err != nil {
		t.Fatal(err)
	}
	if err := yaml.UnmarshalStrict([]byte(docs[1]), &binding); err != nil {
		t.Fatal(err)
	}
	if binding.Spec.PolicyName != policy.Name || binding.Spec.ValidationActions[0] != admission.Deny || *policy.Spec.FailurePolicy != admission.Fail {
		t.Fatal("policy is not enforced")
	}

	env, err := cel.NewEnv(cel.Variable("request", cel.DynType), cel.Variable("object", cel.DynType), cel.Variable("oldObject", cel.DynType), cel.Variable("variables", cel.DynType))
	if err != nil {
		t.Fatal(err)
	}
	compile := func(s string) cel.Program {
		ast, issues := env.Compile(s)
		if issues.Err() != nil {
			t.Fatal(issues.Err())
		}
		p, err := env.Program(ast)
		if err != nil {
			t.Fatal(err)
		}
		return p
	}
	match := compile(policy.Spec.MatchConditions[0].Expression)
	variables := make([]cel.Program, len(policy.Spec.Variables))
	for i, v := range policy.Spec.Variables {
		variables[i] = compile(v.Expression)
	}
	checks := make([]cel.Program, len(policy.Spec.Validations))
	for i, v := range policy.Spec.Validations {
		checks[i] = compile(v.Expression)
	}
	for _, tc := range []struct {
		name, user, sub string
		edit            func(*unstructured.Unstructured)
		allow           bool
	}{
		{"own report", "nexus-agent-one", "", func(u *unstructured.Unstructured) {
			a := u.GetAnnotations()
			a[domain+"players"] = "0"
			u.SetAnnotations(a)
		}, true},
		{"other server", "nexus-agent-two", "", nil, false},
		{"server status", "nexus-agent-one", "status", nil, false},
		{"replace runtime", "nexus-agent-one", "", func(u *unstructured.Unstructured) { u.Object["spec"] = map[string]any{"image": "different"} }, false},
		{"modify status", "nexus-agent-one", "", func(u *unstructured.Unstructured) { u.Object["status"] = map[string]any{"phase": "Ready"} }, false},
		{"remove protected key", "nexus-agent-one", "", func(u *unstructured.Unstructured) { u.SetAnnotations(nil) }, false},
		{"request retirement", "nexus-agent-one", "", func(u *unstructured.Unstructured) {
			a := u.GetAnnotations()
			a[domain+"save-request"] = "other"
			u.SetAnnotations(a)
		}, false},
		{"add finalizer", "nexus-agent-one", "", func(u *unstructured.Unstructured) { u.SetFinalizers([]string{"foreign"}) }, false},
		{"change label", "nexus-agent-one", "", func(u *unstructured.Unstructured) { u.SetLabels(map[string]string{"fleet": "another"}) }, false},
		{"edit ownership", "nexus-agent-one", "", func(u *unstructured.Unstructured) {
			u.Object["metadata"].(map[string]any)["managedFields"] = []any{map[string]any{"manager": "another"}}
		}, false},
		{"operator lifecycle", "nexus-operator", "", func(u *unstructured.Unstructured) { u.SetAnnotations(nil) }, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			old := &unstructured.Unstructured{Object: map[string]any{"spec": map[string]any{"image": "paper"}, "metadata": map[string]any{"name": "one", "namespace": "games", "annotations": map[string]any{domain + "retirement-id": "1"}}}}
			obj := old.DeepCopy()
			if tc.edit != nil {
				tc.edit(obj)
			}
			vars := map[string]any{}
			args := map[string]any{"variables": vars, "oldObject": old.Object, "object": obj.Object, "request": map[string]any{"name": "one", "namespace": "games", "subResource": tc.sub, "operation": "UPDATE", "userInfo": map[string]any{"username": "system:serviceaccount:games:" + tc.user}}}
			applies, _, err := match.Eval(args)
			if err != nil {
				t.Fatal(err)
			}
			allowed := true
			if applies.Value() == true {
				for i, v := range variables {
					out, _, err := v.Eval(args)
					if err != nil {
						t.Fatal(err)
					}
					vars[policy.Spec.Variables[i].Name] = out
				}
				for _, v := range checks {
					out, _, err := v.Eval(args)
					if err != nil {
						t.Fatal(err)
					}
					if out.Value() != true {
						allowed = false
					}
				}
			}
			if allowed != tc.allow {
				t.Fatalf("admission=%v want %v", allowed, tc.allow)
			}
		})
	}
}
