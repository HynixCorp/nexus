package autoscaler

import (
	"fmt"
	"maps"
	"math"
	"slices"
	"sort"
	"strconv"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/util/validation"
	"k8s.io/component-helpers/resource"
	"k8s.io/component-helpers/scheduling/corev1/nodeaffinity"
	"k8s.io/klog/v2"
)

const cpuAnnotation = "nexus.jcedeno.us/allocatable-millicpu"

type capacity struct{ memory, cpu, pods int64 }

func requests(p *core.Pod) capacity {
	r := resource.PodRequests(p, resource.PodResourcesOptions{})
	return capacity{r.Memory().Value(), r.Cpu().MilliValue(), 1}
}

func (a *capacity) take(b capacity) {
	a.memory -= b.memory
	a.cpu -= b.cpu
	a.pods -= b.pods
}

func (a capacity) fits(b capacity) bool {
	return a.memory >= b.memory && a.cpu >= b.cpu && a.pods >= b.pods
}

func (a poolView) capacity() capacity {
	cpu, _ := strconv.ParseInt(a.pool.Annotations[cpuAnnotation], 10, 32)
	// A VM has no reported kubelet pod limit until it registers.
	return capacity{int64(a.pool.Spec.NodeMemoryMB) << 20, cpu, math.MaxInt64}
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
	if s.MaxNodes < 0 || s.MinNodes < 0 || s.MinNodes > s.MaxNodes || s.HourlyCostMilliUSD <= 0 ||
		s.NodeMemoryMB <= 0 ||
		s.ScaleDownAfterSeconds < 0 {
		return fmt.Errorf("invalid pool capacity, price or bounds")
	}
	if s.Region == "" || s.Plan == "" || s.Image == "" {
		return fmt.Errorf("region, plan and image are required")
	}
	template := templateNode(p, "")
	for _, t := range template.Spec.Taints {
		if len(validation.IsQualifiedName(t.Key))+len(validation.IsValidLabelValue(t.Value)) > 0 ||
			(t.Effect != core.TaintEffectNoSchedule && t.Effect != core.TaintEffectNoExecute && t.Effect != core.TaintEffectPreferNoSchedule) {
			return fmt.Errorf("invalid node taint %q", t.Key)
		}
	}
	for k, v := range template.Labels {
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
		if !slices.ContainsFunc(
			p.Spec.Tolerations,
			func(tol core.Toleration) bool { return tol.ToleratesTaint(klog.Background(), &t, false) },
		) {
			return false
		}
	}
	return true
}

func active(p *core.Pod) bool {
	return p.Status.Phase != core.PodSucceeded && p.Status.Phase != core.PodFailed
}

func pending(p *core.Pod) bool {
	if p.Labels[api.LabelServerID] == "" || p.Spec.NodeName != "" || !active(p) || p.DeletionTimestamp != nil ||
		len(p.Spec.SchedulingGates) > 0 {
		return false
	}
	return slices.ContainsFunc(p.Status.Conditions, func(c core.PodCondition) bool {
		return c.Type == core.PodScheduled && c.Status == core.ConditionFalse &&
			c.Reason == core.PodReasonUnschedulable
	})
}

// The operator's PVC-less game pods use the default scheduler. Do not buy
// capacity for a hard constraint that this CPU/memory estimator cannot model.
func estimable(p *core.Pod) bool {
	spec := &p.Spec
	if (spec.SchedulerName != "" && spec.SchedulerName != "default-scheduler") || len(spec.ResourceClaims) > 0 {
		return false
	}
	if a := spec.Affinity; a != nil &&
		((a.PodAffinity != nil && len(a.PodAffinity.RequiredDuringSchedulingIgnoredDuringExecution) > 0) || (a.PodAntiAffinity != nil && len(a.PodAntiAffinity.RequiredDuringSchedulingIgnoredDuringExecution) > 0)) {
		return false
	}
	for _, t := range spec.TopologySpreadConstraints {
		if t.WhenUnsatisfiable == core.DoNotSchedule {
			return false
		}
	}
	for _, v := range spec.Volumes {
		if v.PersistentVolumeClaim != nil || v.Ephemeral != nil {
			return false
		}
	}
	for _, containers := range [][]core.Container{spec.Containers, spec.InitContainers} {
		for _, c := range containers {
			for _, port := range c.Ports {
				if port.HostPort != 0 {
					return false
				}
			}
		}
	}
	for k, v := range resource.PodRequests(p, resource.PodResourcesOptions{}) {
		if k != core.ResourceCPU && k != core.ResourceMemory && !v.IsZero() {
			return false
		}
	}
	return true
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
	nodes                  int
	spend                  int64
	cooldown, joinDeadline time.Duration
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
		if pending(p) && estimable(p) {
			jobs = append(jobs, p)
		}
		if active(p) && p.Spec.NodeName != "" {
			r := requests(p)
			u := used[p.Spec.NodeName]
			u.pods += r.pods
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
		slots := n.Status.Allocatable[core.ResourcePods]
		c := capacity{n.Status.Allocatable.Memory().Value(), n.Status.Allocatable.Cpu().MilliValue(), slots.Value()}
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
			_, listed := v.inventory[s.Name]
			booting := (s.State == "joining" && listed) || s.State == "provisioning"
			if booting && now.Sub(s.CreatedAt.Time) < lim.joinDeadline {
				c := v.capacity()
				c.take(used[s.Name])
				bins = append(bins, bin{templateNode(p, s.Name), c})
			}
		}
	}
	add := func(v *poolView) bool {
		p := v.pool
		price := int64(p.Spec.HourlyCostMilliUSD)
		if p.Spec.Provider == api.ProviderStatic || p.DeletionTimestamp != nil || blocked[p.Name] ||
			len(v.status.Nodes)+planned[p.Name] >= int(p.Spec.MaxNodes) ||
			count >= lim.nodes ||
			spend+price > lim.spend {
			return false
		}
		count++
		spend += price
		planned[p.Name]++
		bins = append(bins, bin{templateNode(p, ""), v.capacity()})
		return true
	}
	for _, v := range views {
		for len(v.status.Nodes)+planned[v.pool.Name] < int(v.pool.Spec.MinNodes) {
			if !add(v) {
				break
			}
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
	return slices.ContainsFunc(
		n.Status.Conditions,
		func(c core.NodeCondition) bool { return c.Type == core.NodeReady && c.Status == core.ConditionTrue },
	)
}
