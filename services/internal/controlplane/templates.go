package controlplane

import (
	"cmp"
	"context"
	"fmt"
	"maps"
	"slices"
	"strconv"
	"strings"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	kerrors "k8s.io/apimachinery/pkg/api/errors"
	"k8s.io/apimachinery/pkg/types"
	"k8s.io/apimachinery/pkg/util/validation"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// ListTemplates returns the namespace's current server blueprints.
func (s *Service) ListTemplates(ctx context.Context, req *connect.Request[v1.ListTemplatesRequest]) (*connect.Response[v1.ListTemplatesResponse], error) {
	viewer, err := optionalPlayerID(req.Msg.ViewerUuid)
	if err != nil {
		return nil, err
	}
	var list api.ServerTemplateList
	if err := s.catalog.List(ctx, &list, client.InNamespace(s.config.Namespace)); err != nil {
		return nil, err
	}
	slices.SortFunc(list.Items, func(a, b api.ServerTemplate) int { return cmp.Compare(a.Name, b.Name) })
	response := &v1.ListTemplatesResponse{}
	err = s.store.Read(ctx, func(tx transaction) error {
		_, plan, err := playerPlan(tx, viewer)
		if err != nil {
			return err
		}
		for _, cr := range list.Items {
			t := templateMessage(&cr)
			if req.Msg.PlayerCreatableOnly && !t.PlayerCreatable {
				continue
			}
			if viewer != "" && identity(ctx).Role != "admin" {
				required, err := namedPlan(tx, t.RequiredPlan)
				if err != nil {
					return err
				}
				if !t.PlayerCreatable || plan.Rank < required.Rank ||
					t.DefaultResources.MemoryMb > plan.MaxMemoryMB ||
					(cr.Spec.Kind == api.KindPersistent || cr.Spec.Persistence.Mode == api.PersistenceSnapshot) && !plan.Persistent {
					continue
				}
			}
			response.Templates = append(response.Templates, t)
		}
		return nil
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(response), nil
}

func (s *Service) template(ctx context.Context, id string) (*api.ServerTemplate, error) {
	if len(validation.IsDNS1123Subdomain(id)) > 0 {
		return nil, invalid("template_id must name a ServerTemplate")
	}
	var template api.ServerTemplate
	if err := s.kube.Get(ctx, types.NamespacedName{Namespace: s.config.Namespace, Name: id}, &template); err != nil {
		if kerrors.IsNotFound(err) {
			return nil, rpcError(connect.CodeNotFound, "template not found")
		}
		return nil, err
	}
	return &template, nil
}

func templateMessage(template *api.ServerTemplate) *v1.Template {
	spec := template.Spec
	result := &v1.Template{
		Id: template.Name, DisplayName: spec.DisplayName, Description: spec.Description,
		Kind: kind(spec.Kind), GameType: spec.GameType, Icon: spec.Icon,
		DefaultResources:  resources(spec.MemoryMB, spec.Resources),
		DefaultMaxPlayers: cmp.Or(spec.MaxPlayers, 20),
		RequiredPlan:      cmp.Or(spec.RequiredPlan, "free"),
		PlayerCreatable:   spec.PlayerCreatable && (spec.Kind == api.KindPersistent || spec.Kind == api.KindCustomGame),
		DefaultVisibility: templateVisibility(spec.DefaultVisibility),
	}
	for _, option := range spec.Options {
		value, found := spec.DefaultSettings[option.Key]
		if !found {
			value = option.DefaultValue
		}
		result.Options = append(result.Options, &v1.TemplateOption{
			Key: option.Key, DisplayName: option.DisplayName, Description: option.Description,
			Type: option.Type, DefaultValue: value, Choices: slices.Clone(option.Choices), Min: option.Min, Max: option.Max,
		})
	}
	return result
}

func templateSettings(spec api.ServerTemplateSpec, provided map[string]string, previous map[string]string, updating bool) (map[string]string, error) {
	options := make(map[string]api.TemplateOption, len(spec.Options))
	effective := make(map[string]string)
	for _, option := range spec.Options {
		options[option.Key] = option
		if option.DefaultValue != "" {
			effective[option.Key] = option.DefaultValue
		}
	}
	maps.Copy(effective, spec.DefaultSettings)
	for key, value := range effective {
		if option, found := options[key]; found {
			if err := validateOption(option, value); err != nil {
				return nil, rpcError(connect.CodeFailedPrecondition, "template default is invalid: "+err.Error())
			}
		}
	}
	maps.Copy(effective, previous)
	if len(provided) > 128 {
		return nil, invalid("too many setting overrides")
	}
	for key, value := range provided {
		option, found := options[key]
		if !found {
			return nil, invalid(fmt.Sprintf("unknown setting %q", key))
		}
		if updating && value == "" {
			delete(effective, key)
			// The operator always merges DefaultSettings into the instance.
			if defaultValue, found := spec.DefaultSettings[key]; found {
				effective[key] = defaultValue
			}
			continue
		}
		if err := validateOption(option, value); err != nil {
			return nil, err
		}
		effective[key] = value
	}
	return effective, nil
}

func validateOption(option api.TemplateOption, value string) error {
	valid := len(value) <= 4096 && !strings.ContainsRune(value, 0)
	if valid {
		switch option.Type {
		case "bool":
			valid = value == "true" || value == "false"
		case "int":
			number, err := strconv.ParseInt(value, 10, 32)
			// Both zero means the template omitted bounds.
			valid = err == nil && (option.Min == 0 && option.Max == 0 ||
				number >= int64(option.Min) && number <= int64(option.Max))
		case "enum":
			valid = slices.Contains(option.Choices, value)
		case "multi_enum":
			seen := make(map[string]bool)
			if value != "" {
				for _, choice := range strings.Split(value, ",") {
					if !slices.Contains(option.Choices, choice) || seen[choice] {
						valid = false
						break
					}
					seen[choice] = true
				}
			}
		case "string":
		default:
			valid = false
		}
	}
	if !valid {
		return invalid(fmt.Sprintf("setting %q requires a valid %s value", option.Key, option.Type))
	}
	return nil
}

// templateVisibility maps a ServerTemplate's defaultVisibility to the API enum.
// An empty or unknown value leaves it unspecified, which creation treats as unlisted.
func templateVisibility(value string) v1.Visibility {
	switch value {
	case "Public":
		return v1.Visibility_VISIBILITY_PUBLIC
	case "Unlisted":
		return v1.Visibility_VISIBILITY_UNLISTED
	case "Private":
		return v1.Visibility_VISIBILITY_PRIVATE
	default:
		return v1.Visibility_VISIBILITY_UNSPECIFIED
	}
}
