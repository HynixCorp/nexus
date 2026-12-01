package webauth

import (
	"bytes"
	"context"
	"errors"
	"log/slog"
	"net/http"
	"net/netip"
	"strconv"
	"strings"
	"sync"
	"testing"
	"time"

	"connectrpc.com/connect"
	"github.com/prometheus/client_golang/prometheus"
	dto "github.com/prometheus/client_model/go"
)

// safeBuffer collects log output written from request goroutines.
type safeBuffer struct {
	mu  sync.Mutex
	buf bytes.Buffer
}

func (b *safeBuffer) Write(p []byte) (int, error) {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.Write(p)
}

func (b *safeBuffer) String() string {
	b.mu.Lock()
	defer b.mu.Unlock()
	return b.buf.String()
}

func withProxies(t *testing.T, s *Service, value string, resolve resolver) *safeBuffer {
	t.Helper()
	logs := &safeBuffer{}
	s.log = slog.New(slog.NewTextHandler(logs, nil))
	proxies, err := parseProxies(value, resolve, s.log)
	if err != nil {
		t.Fatal(err)
	}
	if len(proxies.hosts) > 0 {
		proxies.refresh(s.now())
	}
	s.proxies = proxies
	return logs
}

func TestParseProxies(t *testing.T) {
	cases := []struct {
		value, err   string
		static       []string
		hosts        []string
		isConfigured bool
	}{
		{value: ""},
		{value: " , "},
		{value: "10.0.0.7/24, 192.0.2.9", static: []string{"10.0.0.0/24", "192.0.2.9/32"}, isConfigured: true},
		{value: "::ffff:10.0.0.1, 2001:db8::/48", static: []string{"10.0.0.1/32", "2001:db8::/48"}, isConfigured: true},
		{value: "nexus-dashboard.nexus.svc.cluster.local", hosts: []string{"nexus-dashboard.nexus.svc.cluster.local"}, isConfigured: true},
		{value: "10.0.0.0/33", err: "invalid"},
		{value: "proxy with space", err: "invalid"},
		{value: "10.0.0.256", err: "invalid"},
	}
	for _, tc := range cases {
		t.Run(tc.value, func(t *testing.T) {
			set, err := parseProxies(tc.value, systemResolver, slog.Default())
			if tc.err != "" {
				if err == nil || !strings.Contains(err.Error(), tc.err) {
					t.Fatalf("expected %q error, got %v", tc.err, err)
				}
				return
			}
			if err != nil {
				t.Fatal(err)
			}
			var static []string
			for _, prefix := range set.static {
				static = append(static, prefix.String())
			}
			if strings.Join(static, ",") != strings.Join(tc.static, ",") ||
				strings.Join(set.hosts, ",") != strings.Join(tc.hosts, ",") || set.configured() != tc.isConfigured {
				t.Fatalf("parsed %v %v", static, set.hosts)
			}
		})
	}
}

// TestTwoTrustedHops models client → ingress controller → dashboard nginx →
// control plane, where the client forges the leftmost X-Forwarded-For entries.
func TestTwoTrustedHops(t *testing.T) {
	s, _ := testService(t, "http://unused.invalid")
	resolve := func(_ context.Context, host string) ([]netip.Addr, error) {
		if host != "nexus-dashboard.nexus.svc.cluster.local" {
			return nil, errors.New("unexpected host " + host)
		}
		return []netip.Addr{netip.MustParseAddr("10.42.3.17"), netip.MustParseAddr("10.42.5.2")}, nil
	}
	logs := withProxies(t, s, "10.42.0.0/28, nexus-dashboard.nexus.svc.cluster.local", resolve)
	cases := []struct{ name, peer, forwarded, want string }{
		{name: "forged public leftmost", peer: "10.42.3.17:5100", forwarded: "203.0.113.66, 198.51.100.7, 10.42.0.9", want: "198.51.100.7"},
		{name: "forged trusted leftmost", peer: "10.42.5.2:5100", forwarded: "10.42.0.1, 198.51.100.7, 10.42.0.9", want: "198.51.100.7"},
		{name: "split headers", peer: "10.42.3.17:5100", forwarded: "203.0.113.66|198.51.100.7, 10.42.0.9", want: "198.51.100.7"},
		{name: "ingress missing", peer: "10.42.3.17:5100", forwarded: "198.51.100.7", want: "198.51.100.7"},
		{name: "garbage hop", peer: "10.42.3.17:5100", forwarded: "198.51.100.7, not-an-ip", want: "10.42.3.17"},
		{name: "other pod forges", peer: "10.42.9.9:5100", forwarded: "198.51.100.7, 10.42.0.9", want: "10.42.9.9"},
		{name: "direct client", peer: "198.51.100.8:5100", forwarded: "10.42.0.9", want: "198.51.100.8"},
		{name: "unparsable peer", peer: "pipe", want: "invalid IP"},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			header := http.Header{}
			for value := range strings.SplitSeq(tc.forwarded, "|") {
				if value != "" {
					header.Add("X-Forwarded-For", value)
				}
			}
			if got := s.clientIP(tc.peer, header).String(); got != tc.want {
				t.Fatalf("client IP %s, want %s", got, tc.want)
			}
		})
	}
	if !strings.Contains(logs.String(), "peer=10.42.9.9") || strings.Count(logs.String(), "untrusted private peer") != 1 {
		t.Fatalf("expected one warning for the forging pod, got %q", logs.String())
	}
}

func TestProxyHostRefresh(t *testing.T) {
	s, _ := testService(t, "http://unused.invalid")
	now := time.Unix(1_800_000_000, 0)
	s.now = func() time.Time { return now }
	var mu sync.Mutex
	answer, fail := "10.42.3.17", false
	calls := make(chan struct{}, 8)
	resolve := func(context.Context, string) ([]netip.Addr, error) {
		defer func() { calls <- struct{}{} }()
		mu.Lock()
		defer mu.Unlock()
		if fail {
			return nil, errors.New("dns down")
		}
		return []netip.Addr{netip.MustParseAddr(answer)}, nil
	}
	withProxies(t, s, "dashboard.nexus.svc", resolve)
	<-calls
	header := http.Header{"X-Forwarded-For": {"198.51.100.7"}}
	if got := s.clientIP("10.42.3.17:1", header).String(); got != "198.51.100.7" {
		t.Fatalf("resolved proxy not trusted: %s", got)
	}
	mu.Lock()
	answer, fail = "10.42.7.7", true
	mu.Unlock()
	now = now.Add(proxyRefresh)
	s.clientIP("10.42.3.17:1", header)
	<-calls
	waitIdle(t, s.proxies)
	if got := s.clientIP("10.42.3.17:1", header).String(); got != "198.51.100.7" {
		t.Fatalf("failed lookup dropped the last good answer: %s", got)
	}
	mu.Lock()
	fail = false
	mu.Unlock()
	now = now.Add(proxyRefresh)
	s.clientIP("10.42.3.17:1", header)
	<-calls
	waitIdle(t, s.proxies)
	if got := s.clientIP("10.42.3.17:1", header).String(); got != "10.42.3.17" {
		t.Fatalf("replaced proxy pod still trusted: %s", got)
	}
	if got := s.clientIP("10.42.7.7:1", header).String(); got != "198.51.100.7" {
		t.Fatalf("new proxy pod not trusted: %s", got)
	}
}

func waitIdle(t *testing.T, p *proxySet) {
	t.Helper()
	deadline := time.Now().Add(5 * time.Second)
	for time.Now().Before(deadline) {
		p.mu.Lock()
		idle := !p.refreshing
		p.mu.Unlock()
		if idle {
			return
		}
		time.Sleep(time.Millisecond)
	}
	t.Fatal("proxy refresh did not finish")
}

// TestNoProxiesBehindNginxWarns covers the default chart: the dashboard nginx
// forwards X-Forwarded-For but no trusted proxies are configured, so every
// client shares the nginx pod's bucket. The service must say so, rate-limited.
func TestNoProxiesBehindNginxWarns(t *testing.T) {
	s, _ := testService(t, "http://unused.invalid")
	now := time.Unix(1_800_000_000, 0)
	s.now = func() time.Time { return now }
	logs := withProxies(t, s, "", nil)
	metric := untrustedForwarded.WithLabelValues("false")
	before := counterValue(t, metric)
	nginx := "10.42.3.17:41000"
	for i := range clientBurst {
		header := http.Header{"X-Forwarded-For": {"198.51.100." + strconv.Itoa(i+1)}}
		if err := s.clientLimit(t.Context(), "oauth", nginx, header); err != nil {
			t.Fatalf("attempt %d: %v", i, err)
		}
	}
	err := s.clientLimit(t.Context(), "oauth", nginx, http.Header{"X-Forwarded-For": {"203.0.113.1"}})
	if connect.CodeOf(err) != connect.CodeResourceExhausted {
		t.Fatalf("clients behind an untrusted nginx should share one bucket: %v", err)
	}
	if got := counterValue(t, metric) - before; got != clientBurst+1 {
		t.Fatalf("metric counted %v requests", got)
	}
	if n := strings.Count(logs.String(), "untrusted private peer"); n != 1 || !strings.Contains(logs.String(), "trusted_proxies_configured=false") {
		t.Fatalf("expected one rate-limited warning, got %q", logs.String())
	}
	now = now.Add(forwardWarnEvery)
	s.clientIP(nginx, http.Header{"X-Forwarded-For": {"203.0.113.1"}})
	if n := strings.Count(logs.String(), "untrusted private peer"); n != 2 {
		t.Fatalf("warning not repeated after the interval: %d", n)
	}
	s.clientIP("198.51.100.20:1", http.Header{"X-Forwarded-For": {"203.0.113.1"}})
	s.clientIP(nginx, http.Header{})
	if got := counterValue(t, metric) - before; got != clientBurst+2 {
		t.Fatalf("public peers and plain requests must not count: %v", got)
	}
}

func TestClientBuckets(t *testing.T) {
	cases := []struct{ ip, client, network string }{
		{ip: "192.0.2.1", client: "192.0.2.1"},
		{ip: "2001:db8:1:2:aaaa::1", client: "2001:db8:1:2::/64", network: "2001:db8:1::/48"},
		{ip: "", client: "unknown"},
	}
	for _, tc := range cases {
		var ip netip.Addr
		if tc.ip != "" {
			ip = netip.MustParseAddr(tc.ip)
		}
		if client, network := clientBuckets(ip); client != tc.client || network != tc.network {
			t.Errorf("%s: got %s %s", tc.ip, client, network)
		}
	}
}

func TestIPv6Rotation(t *testing.T) {
	s, _ := testService(t, "http://unused.invalid")
	now := time.Unix(1_800_000_000, 0)
	s.now = func() time.Time { return now }
	attempt := func(ip string) error {
		return s.clientLimit(t.Context(), "link-redeem", "["+ip+"]:443", http.Header{})
	}
	t.Run("within one /64", func(t *testing.T) {
		for i := range 40 {
			err := attempt("2001:db8:aa:1::" + hex(i+1))
			if (i < clientBurst) != (err == nil) {
				t.Fatalf("attempt %d from a rotated /128: %v", i, err)
			}
		}
	})
	t.Run("across /64s in one /48", func(t *testing.T) {
		allowed := 0
		for subnet := range 20 {
			for host := range clientBurst {
				if attempt("2001:db8:bb:"+hex(subnet)+"::"+hex(host+1)) == nil {
					allowed++
				}
			}
		}
		if allowed != networkBurst {
			t.Fatalf("the /48 allowed %d attempts, want %d", allowed, networkBurst)
		}
		if err := attempt("2001:db8:cc:1::1"); err != nil {
			t.Fatalf("a neighbouring /48 was throttled: %v", err)
		}
		if err := attempt("192.0.2.77"); err != nil {
			t.Fatalf("IPv4 client throttled: %v", err)
		}
		now = now.Add(time.Minute / networkBurst)
		if err := attempt("2001:db8:bb:99::1"); err != nil {
			t.Fatalf("the /48 ceiling did not refill: %v", err)
		}
	})
}

func hex(n int) string { return strconv.FormatInt(int64(n), 16) }

func counterValue(t *testing.T, counter prometheus.Counter) float64 {
	t.Helper()
	var metric dto.Metric
	if err := counter.Write(&metric); err != nil {
		t.Fatal(err)
	}
	return metric.GetCounter().GetValue()
}
