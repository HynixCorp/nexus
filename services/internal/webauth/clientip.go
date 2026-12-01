package webauth

import (
	"context"
	"errors"
	"log/slog"
	"net"
	"net/http"
	"net/netip"
	"regexp"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"connectrpc.com/connect"
	"github.com/prometheus/client_golang/prometheus"
)

const (
	// clientBurst is the per-client (IPv4 address or IPv6 /64) token bucket size per minute.
	clientBurst = 12
	// browserBurst is the per-client-and-User-Agent token bucket size per minute.
	browserBurst = 8
	// networkBurst caps every client inside one IPv6 /48. It stays below the
	// global ceilings (60 redemptions, 120 Microsoft starts per minute) so a
	// single allocation cannot drain them by rotating /64s.
	networkBurst = 36
	// proxyRefresh is how often trusted proxy host names are re-resolved.
	proxyRefresh = 30 * time.Second
	// forwardWarnEvery rate-limits the untrusted X-Forwarded-For warning.
	forwardWarnEvery = 10 * time.Minute
)

var proxyHostName = regexp.MustCompile(`^[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*\.?$`)

var untrustedForwarded = prometheus.NewCounterVec(prometheus.CounterOpts{
	Name: "nexus_web_untrusted_forwarded_requests_total",
	Help: "Rate-limited sign-in requests that carried X-Forwarded-For from a private peer that is not a trusted proxy. " +
		"All clients behind such a peer share one rate-limit bucket; configure NEXUS_WEB_TRUSTED_PROXY_CIDRS.",
}, []string{"proxies_configured"})

func init() { prometheus.MustRegister(untrustedForwarded) }

// resolver looks up the addresses behind a trusted proxy host name.
type resolver func(ctx context.Context, host string) ([]netip.Addr, error)

func systemResolver(ctx context.Context, host string) ([]netip.Addr, error) {
	return net.DefaultResolver.LookupNetIP(ctx, "ip", host)
}

// proxySet holds the trusted reverse proxies: static prefixes plus host names
// (typically headless Services selecting exactly the proxy pods) that are
// re-resolved in the background. A failed lookup keeps the last good answer.
type proxySet struct {
	static  []netip.Prefix
	hosts   []string
	resolve resolver
	log     *slog.Logger

	resolved   atomic.Pointer[[]netip.Addr]
	mu         sync.Mutex
	refreshed  time.Time
	refreshing bool
}

// parseProxies parses comma-separated CIDRs, bare IP addresses and DNS names.
func parseProxies(value string, resolve resolver, log *slog.Logger) (*proxySet, error) {
	set := &proxySet{resolve: resolve, log: log}
	for entry := range strings.SplitSeq(value, ",") {
		entry = strings.TrimSpace(entry)
		if entry == "" {
			continue
		}
		if prefix, err := netip.ParsePrefix(entry); err == nil {
			set.static = append(set.static, prefix.Masked())
		} else if addr, err := netip.ParseAddr(entry); err == nil {
			set.static = append(set.static, netip.PrefixFrom(addr.Unmap(), addr.Unmap().BitLen()))
		} else if proxyHostName.MatchString(entry) && strings.ContainsAny(entry, "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ") {
			set.hosts = append(set.hosts, entry)
		} else {
			return nil, errors.New("invalid NEXUS_WEB_TRUSTED_PROXY_CIDRS entry " + entry)
		}
	}
	return set, nil
}

func (p *proxySet) configured() bool { return len(p.static) > 0 || len(p.hosts) > 0 }

// contains reports whether ip is a trusted proxy, scheduling a background
// re-resolution of host names when the cached answer is older than proxyRefresh.
func (p *proxySet) contains(ip netip.Addr, now time.Time) bool {
	for _, prefix := range p.static {
		if prefix.Contains(ip) {
			return true
		}
	}
	if len(p.hosts) == 0 {
		return false
	}
	p.mu.Lock()
	if !p.refreshing && now.Sub(p.refreshed) >= proxyRefresh {
		p.refreshing = true
		go p.refresh(now)
	}
	p.mu.Unlock()
	if addrs := p.resolved.Load(); addrs != nil {
		for _, addr := range *addrs {
			if addr == ip {
				return true
			}
		}
	}
	return false
}

// refresh resolves every host name; on any failure the previous answer stays.
func (p *proxySet) refresh(now time.Time) {
	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	var addrs []netip.Addr
	var failed error
	for _, host := range p.hosts {
		found, err := p.resolve(ctx, host)
		if err != nil {
			failed = err
			break
		}
		for _, addr := range found {
			addrs = append(addrs, addr.Unmap())
		}
	}
	if failed != nil {
		p.log.Warn("resolve trusted web proxies", "hosts", p.hosts, "error", failed)
	} else {
		p.resolved.Store(&addrs)
	}
	p.mu.Lock()
	p.refreshed, p.refreshing = now, false
	p.mu.Unlock()
}

// clientIP walks only through trusted proxy hops, starting with the TCP peer.
// It returns the invalid address when the peer cannot be parsed.
func (s *Service) clientIP(peer string, headers http.Header) netip.Addr {
	host, _, err := net.SplitHostPort(peer)
	if err != nil {
		host = peer
	}
	ip, err := netip.ParseAddr(host)
	if err != nil {
		return netip.Addr{}
	}
	ip = ip.Unmap()
	hops := strings.Split(strings.Join(headers.Values("X-Forwarded-For"), ","), ",")
	now := s.now()
	for i := len(hops) - 1; i >= 0; i-- {
		if !s.proxies.contains(ip, now) {
			if strings.TrimSpace(hops[i]) != "" {
				s.noteUntrustedForward(ip)
			}
			break
		}
		next, err := netip.ParseAddr(strings.TrimSpace(hops[i]))
		if err != nil {
			break
		}
		ip = next.Unmap()
	}
	return ip
}

// noteUntrustedForward counts, and logs at most every forwardWarnEvery, an
// X-Forwarded-For header that arrived from a private peer that is not trusted:
// usually a reverse proxy missing from NEXUS_WEB_TRUSTED_PROXY_CIDRS, which
// puts every client behind it into one shared rate-limit bucket.
func (s *Service) noteUntrustedForward(peer netip.Addr) {
	if !peer.IsPrivate() && !peer.IsLoopback() && !peer.IsLinkLocalUnicast() {
		return
	}
	configured := s.proxies.configured()
	untrustedForwarded.WithLabelValues(map[bool]string{true: "true", false: "false"}[configured]).Inc()
	now := s.now().UnixNano()
	last := s.forwardWarned.Load()
	if last != 0 && now-last < int64(forwardWarnEvery) || !s.forwardWarned.CompareAndSwap(last, now) {
		return
	}
	s.log.Warn("X-Forwarded-For arrived from an untrusted private peer; every client behind it shares one sign-in rate-limit bucket. "+
		"Add each reverse proxy hop (ingress controller, dashboard nginx) to NEXUS_WEB_TRUSTED_PROXY_CIDRS (chart value auth.web.trustedProxyCIDRs), "+
		"but never the whole pod CIDR: any pod in it could then forge X-Forwarded-For.",
		"peer", peer.String(), "trusted_proxies_configured", configured)
}

// clientBuckets returns the rate-limit identity of a client and, for IPv6, the
// enclosing /48 that shares a wider ceiling. IPv6 clients are keyed by /64
// because a single subscriber usually controls a whole /64.
func clientBuckets(ip netip.Addr) (client, network string) {
	if !ip.IsValid() {
		return "unknown", ""
	}
	if ip.Is4() {
		return ip.String(), ""
	}
	client64, _ := ip.Prefix(64)
	network48, _ := ip.Prefix(48)
	return client64.String(), network48.String()
}

func (s *Service) clientLimit(ctx context.Context, action, peer string, headers http.Header) error {
	client, network := clientBuckets(s.clientIP(peer, headers))
	take := func(scope, identity string, burst int) error {
		key := s.proofKey("bucket:"+action+":"+scope+":", identity)
		ok, err := s.config.Store.AllowToken(ctx, key, s.now(), time.Minute/time.Duration(burst), burst)
		if err != nil {
			return storageError()
		}
		if !ok {
			return rpcError(connect.CodeResourceExhausted, "too many attempts, please wait before retrying")
		}
		return nil
	}
	if err := take("ip", client, clientBurst); err != nil {
		return err
	}
	if network != "" {
		if err := take("net", network, networkBurst); err != nil {
			return err
		}
	}
	if agent := headers.Get("User-Agent"); agent != "" {
		return take("browser", client+"|"+agent, browserBurst)
	}
	return nil
}
