// Package autoscaler provisions and retires cloud capacity for unschedulable Nexus servers.
package autoscaler

import (
	"context"
	"crypto/rand"
	"encoding/base64"
	"errors"
	"fmt"
	"net/http"
	"slices"
	"strconv"
	"strings"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	"github.com/linode/linodego"
	"github.com/vultr/govultr/v3"
	"golang.org/x/oauth2"
	core "k8s.io/api/core/v1"
	"sigs.k8s.io/controller-runtime/pkg/client"
)

// Instance is a verified member of one NodePool's cloud inventory.
type Instance struct {
	ID, Name, IP string
	Created      time.Time
}

// Provider is scoped to one pool UID. Missing instances return ErrMissing.
type Provider interface {
	List(context.Context) ([]Instance, error)
	Get(context.Context, string) (Instance, error)
	Create(context.Context, string, []byte) (Instance, error)
	Delete(context.Context, string) error
}

// ErrMissing indicates that the provider confirmed the ID does not exist.
var ErrMissing = errors.New("instance missing")
var errOwnership = errors.New("instance ownership tags do not match pool and node name")

type ownership struct{ pool *api.NodePool }

func (o ownership) tag() string { return "nexus-" + string(o.pool.UID) }

func (o ownership) tags(name string) []string {
	return []string{o.tag(), "pool-" + o.pool.Name, "node-" + name}
}

func (o ownership) owns(name string, tags []string) bool {
	if !strings.HasPrefix(name, o.pool.Name+"-") {
		return false
	}
	for _, v := range o.tags(name) {
		if !slices.Contains(tags, v) {
			return false
		}
	}
	return true
}

func existing(ctx context.Context, p Provider, name string) (Instance, error) {
	items, err := p.List(ctx)
	if err != nil {
		return Instance{}, err
	}
	for _, i := range items {
		if i.Name == name {
			return i, nil
		}
	}
	return Instance{}, ErrMissing
}

type vultrProvider struct {
	ownership
	api      *govultr.Client
	firewall string
}
type linodeProvider struct {
	ownership
	api      *linodego.Client
	firewall int
}

func cloudProvider(pool *api.NodePool, token, firewall string) (Provider, error) {
	if token == "" || firewall == "" {
		return nil, errors.New("credentials require apiToken and firewallID")
	}
	hc := &http.Client{Timeout: 30 * time.Second}
	switch pool.Spec.Provider {
	case api.ProviderVultr:
		hc.Transport = &oauth2.Transport{Source: oauth2.StaticTokenSource(&oauth2.Token{AccessToken: token})}
		c := govultr.NewClient(hc)
		c.SetRetryLimit(0)
		// govultr drops the response on API errors. Preserve the HTTP status
		// per request to distinguish a confirmed 404 from a transport failure.
		c.OnRequestCompleted(func(req *http.Request, resp *http.Response) {
			if dst, ok := req.Context().Value(statusKey{}).(*int); ok && resp != nil {
				*dst = resp.StatusCode
			}
		})
		return &vultrProvider{ownership{pool}, c, firewall}, nil
	case api.ProviderLinode:
		id, err := strconv.Atoi(firewall)
		if err != nil || id <= 0 {
			return nil, errors.New("invalid Linode firewallID")
		}
		c := linodego.NewClient(hc)
		c.SetToken(token).SetRetryCount(0)
		return &linodeProvider{ownership{pool}, &c, id}, nil
	default:
		return nil, fmt.Errorf("unsupported provider %q", pool.Spec.Provider)
	}
}

// Provider errors can contain request bodies. Expose the operation and status only.
func cloudError(op string, status int) error {
	if status == 404 && (op == "Vultr get" || op == "Linode get") {
		return ErrMissing
	}
	if status == 0 {
		return fmt.Errorf("%s failed without an HTTP response", op)
	}
	return fmt.Errorf("%s failed (HTTP %d)", op, status)
}

type statusKey struct{}

func linodeError(op string, err error) error {
	var e interface{ StatusCode() int }
	if errors.As(err, &e) {
		return cloudError(op, e.StatusCode())
	}
	return cloudError(op, 0)
}

func fromVultr(i *govultr.Instance) Instance {
	t, _ := time.Parse(time.RFC3339, i.DateCreated)
	return Instance{i.ID, i.Label, i.MainIP, t}
}

func (p *vultrProvider) List(ctx context.Context) ([]Instance, error) {
	var out []Instance
	opts := govultr.ListOptions{Tag: p.tag(), PerPage: 100}
	seen := map[string]bool{}
	for {
		var status int
		items, meta, _, err := p.api.Instance.List(context.WithValue(ctx, statusKey{}, &status), &opts)
		if err != nil {
			return nil, cloudError("Vultr list", status)
		}
		for _, i := range items {
			if p.owns(i.Label, i.Tags) {
				out = append(out, fromVultr(&i))
			}
		}
		if meta == nil || meta.Links == nil || meta.Links.Next == "" {
			return out, nil
		}
		opts.Cursor = meta.Links.Next
		if seen[opts.Cursor] {
			return nil, errors.New("repeated inventory cursor")
		}
		seen[opts.Cursor] = true
	}
}

func (p *vultrProvider) Get(ctx context.Context, id string) (Instance, error) {
	var status int
	i, _, err := p.api.Instance.Get(context.WithValue(ctx, statusKey{}, &status), id)
	if err != nil {
		return Instance{}, cloudError("Vultr get", status)
	}
	if i == nil || !p.owns(i.Label, i.Tags) {
		return Instance{}, errOwnership
	}
	return fromVultr(i), nil
}

func (p *vultrProvider) Create(ctx context.Context, name string, data []byte) (Instance, error) {
	if i, err := existing(ctx, p, name); !errors.Is(err, ErrMissing) {
		return i, err
	}
	s := p.pool.Spec
	os, err := strconv.Atoi(s.Image)
	if err != nil || os <= 0 {
		return Instance{}, errors.New("Vultr image must be a numeric OS ID")
	}
	var status int
	i, _, err := p.api.Instance.Create(
		context.WithValue(ctx, statusKey{}, &status),
		&govultr.InstanceCreateReq{
			Region:          s.Region,
			Plan:            s.Plan,
			OSID:            os,
			Label:           name,
			Hostname:        name,
			Tags:            p.tags(name),
			FirewallGroupID: p.firewall,
			UserData:        base64.StdEncoding.EncodeToString(data),
		},
	)
	if err != nil || i == nil {
		return Instance{}, cloudError("Vultr create", status)
	}
	return fromVultr(i), nil
}

func (p *vultrProvider) Delete(ctx context.Context, id string) error {
	if _, err := p.Get(ctx, id); err != nil {
		if errors.Is(err, ErrMissing) {
			return nil
		}
		return err
	}
	var status int
	if err := p.api.Instance.Delete(context.WithValue(ctx, statusKey{}, &status), id); err != nil && status != http.StatusNotFound {
		return cloudError("Vultr delete", status)
	}
	return nil
}

func fromLinode(i *linodego.Instance) Instance {
	v := Instance{ID: strconv.Itoa(i.ID), Name: i.Label}
	if i.Created != nil {
		v.Created = *i.Created
	}
	if len(i.IPv4) > 0 && i.IPv4[0] != nil {
		v.IP = i.IPv4[0].String()
	}
	return v
}

func (p *linodeProvider) List(ctx context.Context) ([]Instance, error) {
	items, err := p.api.ListInstances(ctx, nil)
	if err != nil {
		return nil, linodeError("Linode list", err)
	}
	var out []Instance
	for _, i := range items {
		if p.owns(i.Label, i.Tags) {
			out = append(out, fromLinode(&i))
		}
	}
	return out, nil
}

func (p *linodeProvider) Get(ctx context.Context, id string) (Instance, error) {
	n, err := strconv.Atoi(id)
	if err != nil {
		return Instance{}, err
	}
	i, err := p.api.GetInstance(ctx, n)
	if err != nil {
		return Instance{}, linodeError("Linode get", err)
	}
	if !p.owns(i.Label, i.Tags) {
		return Instance{}, errOwnership
	}
	return fromLinode(i), nil
}

func (p *linodeProvider) Create(ctx context.Context, name string, data []byte) (Instance, error) {
	if i, err := existing(ctx, p, name); !errors.Is(err, ErrMissing) {
		return i, err
	}
	pass := make([]byte, 32)
	rand.Read(pass)
	s := p.pool.Spec
	i, err := p.api.CreateInstance(
		ctx,
		linodego.InstanceCreateOptions{
			Label:               name,
			Tags:                p.tags(name),
			Region:              s.Region,
			Type:                s.Plan,
			Image:               s.Image,
			FirewallID:          p.firewall,
			InterfaceGeneration: linodego.GenerationLegacyConfig,
			RootPass:            base64.RawURLEncoding.EncodeToString(pass),
			Metadata: &linodego.InstanceMetadataOptions{
				UserData: base64.StdEncoding.EncodeToString(data),
			},
		},
	)
	if err != nil {
		return Instance{}, linodeError("Linode create", err)
	}
	return fromLinode(i), nil
}

func (p *linodeProvider) Delete(ctx context.Context, id string) error {
	if _, err := p.Get(ctx, id); err != nil {
		if errors.Is(err, ErrMissing) {
			return nil
		}
		return err
	}
	n, _ := strconv.Atoi(id)
	if err := p.api.DeleteInstance(ctx, n); err != nil && !linodego.IsNotFound(err) {
		return linodeError("Linode delete", err)
	}
	return nil
}

type staticProvider struct {
	reader client.Reader
	pool   string
}

func (p staticProvider) List(ctx context.Context) ([]Instance, error) {
	var nodes core.NodeList
	if err := p.reader.List(ctx, &nodes, client.MatchingLabels{api.LabelNodePool: "dedicated", api.LabelNodeGroup: p.pool}); err != nil {
		return nil, err
	}
	var out []Instance
	for _, n := range nodes.Items {
		out = append(out, Instance{ID: n.Name, Name: n.Name, Created: n.CreationTimestamp.Time})
	}
	return out, nil
}

func (p staticProvider) Get(ctx context.Context, name string) (Instance, error) {
	return existing(ctx, p, name)
}

func (staticProvider) Create(context.Context, string, []byte) (Instance, error) {
	return Instance{}, errors.New("static inventory is read-only")
}

func (staticProvider) Delete(context.Context, string) error {
	return errors.New("static inventory is read-only")
}
