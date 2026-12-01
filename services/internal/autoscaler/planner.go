package autoscaler

import (
	"fmt"
	"maps"
	"slices"
	"sort"
	"strconv"
	"time"

	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/util/validation"
	"k8s.io/component-helpers/resource"
	"k8s.io/component-helpers/scheduling/corev1/nodeaffinity"
	"k8s.io/klog/v2"
)

const cpuAnnotation = "nexus.jcedeno.us/allocatable-millicpu"

type capacity struct{ memory, cpu int64 }

func requests(p *core.Pod) capacity {
	r := resource.PodRequests(p, resource.PodResourcesOptions{})
	return capacity{r.Memory().Value(), r.Cpu().MilliValue()}
}
func (a *capacity) take(b capacity)     { a.memory -= b.memory; a.cpu -= b.cpu }
func (a capacity) fits(b capacity) bool { return a.memory >= b.memory && a.cpu >= b.cpu }
func (a poolView) capacity() capacity {
	cpu, _ := strconv.ParseInt(a.pool.Annotations[cpuAnnotation], 10, 32)
	return capacity{int64(a.pool.Spec.NodeMemoryMB) << 20, cpu}
}

func validatePool(p *api.NodePool) error {
	s := p.Spec
	if s.Provider == api.ProviderStatic {
		return nil
	}
	if len(p.Name) > 44 || len(validation.IsDNS1123Label(p.Name)) != 0 {
		return fmt.Errorf("burst pool name must be a DNS label of at most 44 characters")
	}
	cpu, e := strconv.ParseInt(p.Annotations[cpuAnnotation], 10, 32)
	if e != nil || cpu <= 0 {
		return fmt.Errorf("set %s to positive allocatable millicores", cpuAnnotation)
	}
	if s.MaxNodes < 0 || s.MinNodes < 0 || s.MinNodes > s.MaxNodes || s.HourlyCostMilliUSD <= 0 || s.NodeMemoryMB <= 0 || s.ScaleDownAfterSeconds < 0 {
		return fmt.Errorf("invalid pool capacity, price or bounds")
	}
	if s.Region == "" || s.Plan == "" || s.Image == "" {
		return fmt.Errorf("region, plan and image are required")
	}
	for k, v := range templateNode(p, "").Labels {
		if len(validation.IsQualifiedName(k))+len(validation.IsValidLabelValue(v)) > 0 {
			return fmt.Errorf("invalid node label %q", k)
		}
	}
	return nil
}
func templateNode(p *api.NodePool, name string) *core.Node {
	n := &core.Node{}
	n.Name = name
	n.Labels = maps.Clone(p.Spec.Labels)
	if n.Labels == nil {
		n.Labels = map[string]string{}
	}
	n.Labels[api.LabelRegion] = p.Spec.Region
	n.Labels[api.LabelNodeGroup] = p.Name
	n.Labels[api.LabelNodePool] = "burst"
	n.Spec.Taints = []core.Taint{{Key: api.TaintBurst, Value: "true", Effect: core.TaintEffectNoSchedule}}
	for _, t := range p.Spec.Taints {
		if t.Key != api.TaintBurst || t.Effect != core.TaintEffectNoSchedule {
			n.Spec.Taints = append(n.Spec.Taints, t)
		}
	}
	return n
}
func matches(p *core.Pod, n *core.Node) bool {
	ok, err := nodeaffinity.GetRequiredNodeAffinity(p).Match(n)
	if err != nil || !ok || n.Spec.Unschedulable {
		return false
	}
	for _, t := range n.Spec.Taints {
		if t.Effect == core.TaintEffectPreferNoSchedule {
			continue
		}
		if !slices.ContainsFunc(p.Spec.Tolerations, func(tol core.Toleration) bool { return tol.ToleratesTaint(klog.Background(), &t, false) }) {
			return false
		}
	}
	return true
}
func active(p *core.Pod) bool {
	return p.Status.Phase != core.PodSucceeded && p.Status.Phase != core.PodFailed
}
func pending(p *core.Pod) bool {
	if p.Labels[api.LabelServerID] == "" || p.Spec.NodeName != "" || !active(p) || p.DeletionTimestamp != nil || len(p.Spec.SchedulingGates) > 0 {
		return false
	}
	return slices.ContainsFunc(p.Status.Conditions, func(c core.PodCondition) bool {
		return c.Type == core.PodScheduled && c.Status == core.ConditionFalse && c.Reason == core.PodReasonUnschedulable
	})
}

type poolView struct {
	pool      *api.NodePool
	provider  Provider
	inventory map[string]Instance
	status    api.NodePoolStatus
}
type bin struct {
	node *core.Node
	free capacity
}
type limits struct {
	nodes    int
	spend    int64
	cooldown time.Duration
}

// plan uses first fit decreasing on memory then CPU. Existing and already reserved
// capacity is consumed before selecting a new instance at its full hourly price.
func plan(views []*poolView, nodes []core.Node, pods []core.Pod, lim limits, now time.Time) map[string]int {
	sort.Slice(views, func(i, j int) bool {
		a, b := views[i].pool, views[j].pool
		if a.Spec.HourlyCostMilliUSD != b.Spec.HourlyCostMilliUSD {
			return a.Spec.HourlyCostMilliUSD < b.Spec.HourlyCostMilliUSD
		}
		return a.Name < b.Name
	})
	bins := []bin{}
	used := map[string]capacity{}
	var jobs []*core.Pod
	for i := range pods {
		p := &pods[i]
		if pending(p) {
			jobs = append(jobs, p)
		}
		if active(p) && p.Spec.NodeName != "" {
			r := requests(p)
			u := used[p.Spec.NodeName]
			u.cpu += r.cpu
			u.memory += r.memory
			used[p.Spec.NodeName] = u
		}
	}
	for i := range nodes {
		n := &nodes[i]
		if !ready(n) || n.Spec.Unschedulable || n.DeletionTimestamp != nil {
			continue
		}
		c := capacity{n.Status.Allocatable.Memory().Value(), n.Status.Allocatable.Cpu().MilliValue()}
		c.take(used[n.Name])
		bins = append(bins, bin{n, c})
	}
	count := 0
	var spend int64
	planned := map[string]int{}
	blocked := map[string]bool{}
	for _, v := range views {
		p := v.pool
		if p.Spec.Provider == api.ProviderStatic {
			continue
		}
		for _, s := range v.status.Nodes {
			count++
			spend += int64(p.Spec.HourlyCostMilliUSD)
			if now.Sub(s.CreatedAt.Time) < lim.cooldown {
				blocked[p.Name] = true
			}
			if s.State == "joining" || s.State == "provisioning" {
				bins = append(bins, bin{templateNode(p, s.Name), v.capacity()})
			}
		}
	}
	add := func(v *poolView) bool {
		p := v.pool
		price := int64(p.Spec.HourlyCostMilliUSD)
		if p.Spec.Provider == api.ProviderStatic || p.DeletionTimestamp != nil || blocked[p.Name] || len(v.status.Nodes)+planned[p.Name] >= int(p.Spec.MaxNodes) || count >= lim.nodes || spend+price > lim.spend {
			return false
		}
		count++
		spend += price
		planned[p.Name]++
		bins = append(bins, bin{templateNode(p, ""), v.capacity()})
		return true
	}
	for _, v := range views {
		for len(v.status.Nodes)+planned[v.pool.Name] < int(v.pool.Spec.MinNodes) && add(v) {
		}
	}
	sort.SliceStable(jobs, func(i, j int) bool {
		a, b := requests(jobs[i]), requests(jobs[j])
		if a.memory != b.memory {
			return a.memory > b.memory
		}
		if a.cpu != b.cpu {
			return a.cpu > b.cpu
		}
		return jobs[i].Namespace+"/"+jobs[i].Name < jobs[j].Namespace+"/"+jobs[j].Name
	})
	for _, p := range jobs {
		r := requests(p)
		found := false
		for i := range bins {
			b := &bins[i]
			if b.free.fits(r) && matches(p, b.node) {
				b.free.take(r)
				found = true
				break
			}
		}
		if found {
			continue
		}
		for _, v := range views {
			if v.capacity().fits(r) && matches(p, templateNode(v.pool, "")) && add(v) {
				bins[len(bins)-1].free.take(r)
				break
			}
		}
	}
	return planned
}
func ready(n *core.Node) bool {
	return slices.ContainsFunc(n.Status.Conditions, func(c core.NodeCondition) bool { return c.Type == core.NodeReady && c.Status == core.ConditionTrue })
}
