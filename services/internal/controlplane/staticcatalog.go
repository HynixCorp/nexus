package controlplane

import (
	"bufio"
	"bytes"
	"errors"
	"fmt"
	"io"
	"io/fs"
	"os"
	"path/filepath"
	"slices"
	"strings"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/google/uuid"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
	kyaml "k8s.io/apimachinery/pkg/util/yaml"
	"sigs.k8s.io/controller-runtime/pkg/client"
	"sigs.k8s.io/yaml"
)

// LoadStaticCatalog reads the Nexus catalog objects for the Kubernetes-free
// development mode from a YAML file or from every *.yaml, *.yml and *.json
// file in a directory, in lexical order.
//
// Two document shapes are accepted, so the Helm chart's defaults can be reused
// as they are:
//
//   - Rendered manifests with apiVersion nexus.jcedeno.us/v1alpha1 and kind
//     ServerTemplate, MinecraftServer or ServerFleet, as `helm template` prints
//     them. Several documents may share a file.
//   - Chart values with top-level serverTemplates and serverFleets maps, such as
//     deploy/helm/nexus/values.yaml. Entries with enabled: false are skipped and,
//     as in the chart, a template without a persistence mode is Ephemeral.
//
// Objects without a namespace are placed in namespace. An object in another
// namespace, an unknown kind, an unknown field or a duplicate name is an error.
// Every object receives a UID derived from its kind, namespace and name, so a
// catalog loads with the same identities on every start.
func LoadStaticCatalog(path, namespace string) ([]client.Object, error) {
	if namespace == "" {
		return nil, errors.New("a namespace is required for the static catalog")
	}
	files, err := catalogFiles(path)
	if err != nil {
		return nil, err
	}
	var objects []client.Object
	seen := make(map[string]string)
	for _, file := range files {
		raw, err := os.ReadFile(file)
		if err != nil {
			return nil, fmt.Errorf("read static catalog: %w", err)
		}
		loaded, err := decodeCatalog(raw, namespace)
		if err != nil {
			return nil, fmt.Errorf("static catalog %s: %w", file, err)
		}
		for _, object := range loaded {
			key := fmt.Sprintf("%T/%s", object, object.GetName())
			if previous, found := seen[key]; found {
				return nil, fmt.Errorf("static catalog %s: %s %q is already defined in %s",
					file, kindOf(object), object.GetName(), previous)
			}
			seen[key] = file
			object.SetUID(types.UID(uuid.NewSHA1(uuid.NameSpaceURL,
				[]byte("nexus-static-catalog:"+kindOf(object)+"/"+namespace+"/"+object.GetName())).String()))
			if object.GetGeneration() == 0 {
				object.SetGeneration(1)
			}
			objects = append(objects, object)
		}
	}
	return objects, nil
}

func catalogFiles(path string) ([]string, error) {
	info, err := os.Stat(path)
	if err != nil {
		return nil, fmt.Errorf("open static catalog: %w", err)
	}
	if !info.IsDir() {
		return []string{path}, nil
	}
	var files []string
	err = filepath.WalkDir(path, func(file string, entry fs.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if entry.IsDir() {
			if file != path {
				return filepath.SkipDir
			}
			return nil
		}
		switch strings.ToLower(filepath.Ext(file)) {
		case ".yaml", ".yml", ".json":
			files = append(files, file)
		}
		return nil
	})
	if err != nil {
		return nil, fmt.Errorf("list static catalog: %w", err)
	}
	slices.Sort(files)
	return files, nil
}

// catalogValues is the subset of the chart's values that describes the catalog.
type catalogValues struct {
	ServerTemplates map[string]struct {
		Enabled *bool                  `json:"enabled,omitempty"`
		Spec    api.ServerTemplateSpec `json:"spec"`
	} `json:"serverTemplates"`
	ServerFleets map[string]struct {
		Enabled *bool               `json:"enabled,omitempty"`
		Spec    api.ServerFleetSpec `json:"spec"`
	} `json:"serverFleets"`
}

func decodeCatalog(raw []byte, namespace string) ([]client.Object, error) {
	reader := kyaml.NewYAMLReader(bufio.NewReader(bytes.NewReader(raw)))
	var objects []client.Object
	for index := 1; ; index++ {
		doc, err := reader.Read()
		if errors.Is(err, io.EOF) {
			return objects, nil
		}
		if err != nil {
			return nil, err
		}
		if len(bytes.TrimSpace(doc)) == 0 {
			continue
		}
		var header struct {
			APIVersion      string `json:"apiVersion"`
			Kind            string `json:"kind"`
			ServerTemplates any    `json:"serverTemplates"`
			ServerFleets    any    `json:"serverFleets"`
		}
		if err := yaml.Unmarshal(doc, &header); err != nil {
			return nil, fmt.Errorf("document %d: %w", index, err)
		}
		switch {
		case header.Kind != "":
			object, err := decodeManifest(doc, header.APIVersion, header.Kind, namespace)
			if err != nil {
				return nil, fmt.Errorf("document %d: %w", index, err)
			}
			objects = append(objects, object)
		case header.ServerTemplates != nil || header.ServerFleets != nil:
			values, err := decodeValues(doc, namespace)
			if err != nil {
				return nil, fmt.Errorf("document %d: %w", index, err)
			}
			objects = append(objects, values...)
		default:
			return nil, fmt.Errorf("document %d is neither a Nexus manifest nor chart values with serverTemplates", index)
		}
	}
}

func decodeManifest(doc []byte, apiVersion, kind, namespace string) (client.Object, error) {
	if apiVersion != api.GroupVersion.String() {
		return nil, fmt.Errorf("%s has apiVersion %q, want %q", kind, apiVersion, api.GroupVersion.String())
	}
	var object client.Object
	switch kind {
	case "ServerTemplate":
		object = &api.ServerTemplate{}
	case "MinecraftServer":
		object = &api.MinecraftServer{}
	case "ServerFleet":
		object = &api.ServerFleet{}
	default:
		return nil, fmt.Errorf("kind %q is not part of the static catalog (ServerTemplate, MinecraftServer, ServerFleet)", kind)
	}
	if err := yaml.UnmarshalStrict(doc, object); err != nil {
		return nil, fmt.Errorf("%s: %w", kind, err)
	}
	if object.GetName() == "" {
		return nil, fmt.Errorf("%s has no metadata.name", kind)
	}
	switch object.GetNamespace() {
	case "":
		object.SetNamespace(namespace)
	case namespace:
	default:
		return nil, fmt.Errorf("%s %q is in namespace %q, but the control plane serves %q",
			kind, object.GetName(), object.GetNamespace(), namespace)
	}
	// Status is the operator's to write. A seeded status still lets a
	// MinecraftServer appear as Running in development.
	return object, nil
}

func decodeValues(doc []byte, namespace string) ([]client.Object, error) {
	var values catalogValues
	if err := yaml.Unmarshal(doc, &values); err != nil {
		return nil, err
	}
	var objects []client.Object
	for _, name := range sortedKeys(values.ServerTemplates) {
		entry := values.ServerTemplates[name]
		if entry.Enabled != nil && !*entry.Enabled {
			continue
		}
		spec := entry.Spec
		if spec.Persistence.Mode == "" {
			spec.Persistence.Mode = api.PersistenceEphemeral
		}
		objects = append(objects, &api.ServerTemplate{
			ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: namespace}, Spec: spec,
		})
	}
	for _, name := range sortedKeys(values.ServerFleets) {
		entry := values.ServerFleets[name]
		if entry.Enabled != nil && !*entry.Enabled {
			continue
		}
		objects = append(objects, &api.ServerFleet{
			ObjectMeta: metav1.ObjectMeta{Name: name, Namespace: namespace}, Spec: entry.Spec,
		})
	}
	return objects, nil
}

func sortedKeys[V any](entries map[string]V) []string {
	keys := make([]string, 0, len(entries))
	for key := range entries {
		keys = append(keys, key)
	}
	slices.Sort(keys)
	return keys
}

func kindOf(object client.Object) string {
	switch object.(type) {
	case *api.ServerTemplate:
		return "ServerTemplate"
	case *api.MinecraftServer:
		return "MinecraftServer"
	case *api.ServerFleet:
		return "ServerFleet"
	default:
		return fmt.Sprintf("%T", object)
	}
}
