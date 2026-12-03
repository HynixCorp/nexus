package autoscaler

import (
	"reflect"
	"testing"
	"time"

	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	core "k8s.io/api/core/v1"
	"k8s.io/apimachinery/pkg/api/resource"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
	"k8s.io/apimachinery/pkg/types"
)

func testPool(name string, price int32) *poolView {
	return &poolView{
		pool: &api.NodePool{
			ObjectMeta: metav1.ObjectMeta{
				Name:        name,
				UID:         types.UID("uid-" + name),
				Annotations: map[string]string{cpuAnnotation: "1500"},
			},
			Spec: api.NodePoolSpec{
				Provider:              api.ProviderVultr,
				Region:                "ewr",
				Plan:                  "test",
				Image:                 "2284",
				NodeMemoryMB:          2048,
				HourlyCostMilliUSD:    price,
				MaxNodes:              4,
				ScaleDownAfterSeconds: 60,
				Bootstrap: api.NodeBootstrap{
					JoinURL:    "https://100.64.0.10:6443",
					K3sVersion: "v1.37.2+k3s1",
				},
			},
		},
	}
}

func job() core.Pod {
	return core.Pod{
		ObjectMeta: metav1.ObjectMeta{Labels: map[string]string{api.LabelServerID: "game"}},
		Spec: core.PodSpec{
			Containers: []core.Container{
				{
					Resources: core.ResourceRequirements{
						Requests: core.ResourceList{
							core.ResourceCPU:    resource.MustParse("750m"),
							core.ResourceMemory: resource.MustParse("1Gi"),
						},
					},
				},
			},
			Tolerations: []core.Toleration{
				{Key: api.TaintBurst, Value: "true", Effect: core.TaintEffectNoSchedule},
			},
		},
		Status: core.PodStatus{
			Conditions: []core.PodCondition{
				{Type: core.PodScheduled, Status: core.ConditionFalse, Reason: core.PodReasonUnschedulable},
			},
		},
	}
}

func TestPlan(t *testing.T) {
	now := time.Now()
	type setup func(a, b *poolView, p []core.Pod, lim *limits)
	cases := []struct {
		name   string
		change setup
		want   map[string]int
	}{
		{"cheapest batch", nil, map[string]int{"cheap": 2}},
		{
			"pool full",
			func(a, b *poolView, p []core.Pod, l *limits) { a.pool.Spec.MaxNodes = 1 },
			map[string]int{"cheap": 1, "other": 1},
		},
		{"reservations after restart", func(a, b *poolView, p []core.Pod, l *limits) {
			a.status.Nodes = []api.PoolNode{{State: "provisioning", CreatedAt: metav1.NewTime(now)}}
		}, map[string]int{"other": 1}},
		{
			"cost ceiling",
			func(a, b *poolView, p []core.Pod, l *limits) { l.spend = 10 },
			map[string]int{"cheap": 1},
		},
		{"node ceiling", func(a, b *poolView, p []core.Pod, l *limits) { l.nodes = 0 }, map[string]int{}},
		{
			"insufficient cpu",
			func(a, b *poolView, p []core.Pod, l *limits) { a.pool.Annotations[cpuAnnotation] = "700" },
			map[string]int{"other": 2},
		},
		{"no toleration", func(a, b *poolView, p []core.Pod, l *limits) {
			for i := range p {
				p[i].Spec.Tolerations = nil
			}
		}, map[string]int{}},
		{"required placement", func(a, b *poolView, p []core.Pod, l *limits) {
			for i := range p {
				p[i].Spec.Affinity = &core.Affinity{
					NodeAffinity: &core.NodeAffinity{
						RequiredDuringSchedulingIgnoredDuringExecution: &core.NodeSelector{
							NodeSelectorTerms: []core.NodeSelectorTerm{
								{
									MatchExpressions: []core.NodeSelectorRequirement{
										{
											Key:      api.LabelNodeGroup,
											Operator: core.NodeSelectorOpIn,
											Values:   []string{"other"},
										},
									},
								},
							},
						},
					},
				}
			}
		}, map[string]int{"other": 2}},
		{"region mismatch", func(a, b *poolView, p []core.Pod, l *limits) {
			for i := range p {
				p[i].Spec.NodeSelector = map[string]string{api.LabelRegion: "fra"}
			}
		}, map[string]int{}},
		{"minimum without demand", func(a, b *poolView, p []core.Pod, l *limits) {
			a.pool.Spec.MinNodes = 1
			for i := range p {
				p[i].Status.Conditions = nil
			}
		}, map[string]int{"cheap": 1}},
		{
			"dedicated inventory only",
			func(a, b *poolView, p []core.Pod, l *limits) { a.pool.Spec.Provider = api.ProviderStatic },
			map[string]int{"other": 2},
		},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			a, b := testPool("cheap", 10), testPool("other", 25)
			pods := []core.Pod{job(), job(), job()}
			l := limits{4, 200, time.Minute, time.Hour}
			if tc.change != nil {
				tc.change(a, b, pods, &l)
			}
			got := plan([]*poolView{b, a}, nil, pods, l, now)
			if !reflect.DeepEqual(got, tc.want) {
				t.Errorf("got %v want %v", got, tc.want)
			}
		})
	}
}

func TestReadyCapacitySubtractsBoundRequests(t *testing.T) {
	v := testPool("cheap", 10)
	n := templateNode(v.pool, "cheap-01")
	n.Status.Conditions = []core.NodeCondition{{Type: core.NodeReady, Status: core.ConditionTrue}}
	n.Status.Allocatable = core.ResourceList{
		core.ResourceMemory: resource.MustParse("2Gi"),
		core.ResourceCPU:    resource.MustParse("1500m"),
		core.ResourcePods:   resource.MustParse("110"),
	}
	bound := job()
	bound.Spec.NodeName = n.Name
	for _, count := range []int{1, 2} {
		pods := []core.Pod{bound}
		for range count {
			pods = append(pods, job())
		}
		alloc := plan([]*poolView{v}, []core.Node{*n}, pods, limits{4, 200, 0, time.Hour}, time.Now())
		if alloc["cheap"] != count-1 {
			t.Fatalf("bound requests: %v", alloc)
		}
	}
}

func TestPlanRespectsRemainingPodSlots(t *testing.T) {
	v := testPool("cheap", 10)
	n := templateNode(v.pool, "dedicated")
	n.Status.Conditions = []core.NodeCondition{{Type: core.NodeReady, Status: core.ConditionTrue}}
	n.Status.Allocatable = core.ResourceList{
		core.ResourceCPU: resource.MustParse("8"), core.ResourceMemory: resource.MustParse("8Gi"),
		core.ResourcePods: resource.MustParse("2"),
	}
	bound := job()
	bound.Spec.NodeName = n.Name
	pods := []core.Pod{bound, job(), job()}
	alloc := plan([]*poolView{v}, []core.Node{*n}, pods, limits{4, 200, 0, time.Hour}, time.Now())
	if alloc["cheap"] != 1 {
		t.Fatalf("one pending game exceeds the remaining pod slot, got %v", alloc)
	}
}
