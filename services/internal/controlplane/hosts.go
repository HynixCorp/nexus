package controlplane

import (
	"cmp"
	"context"
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"errors"
	"fmt"
	"math"
	"net"
	"net/netip"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	api "github.com/InfinityZ25/nexus/services/api/v1alpha1"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"github.com/miekg/dns"
	"golang.org/x/net/idna"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/proto"
)

var ipNotation = regexp.MustCompile(`^(?:[0-9]+|0x[0-9a-f]+)(?:\.(?:[0-9]+|0x[0-9a-f]+))*$`)

func normalizeHost(raw string) (string, bool) {
	host, err := idna.Lookup.ToASCII(strings.TrimSpace(raw))
	host = strings.ToLower(strings.TrimSuffix(host, "."))
	if err != nil || len(host) > 253 || !strings.Contains(host, ".") || ipNotation.MatchString(host) {
		return "", false
	}
	if _, err := netip.ParseAddr(host); err == nil {
		return "", false
	}
	for _, label := range strings.Split(host, ".") {
		if !validLabel(label) {
			return "", false
		}
	}
	return host, true
}

type hostCache struct {
	mu       sync.Mutex
	epoch    uint64
	entries  map[string]hostEntry
	byServer map[string]map[string]struct{}
}

type hostEntry struct {
	record  serverRecord
	expires time.Time
}

func newHostCache() *hostCache {
	return &hostCache{entries: make(map[string]hostEntry), byServer: make(map[string]map[string]struct{})}
}

func (c *hostCache) invalidate(serverID string, hosts ...string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.epoch++
	for _, host := range hosts {
		c.remove(host)
	}
	for host := range c.byServer[serverID] {
		delete(c.entries, host)
	}
	delete(c.byServer, serverID)
}

func (c *hostCache) remove(host string) {
	if server := c.entries[host].record.Server; server != nil {
		delete(c.byServer[server.Id], host)
		if len(c.byServer[server.Id]) == 0 {
			delete(c.byServer, server.Id)
		}
	}
	delete(c.entries, host)
}

func (c *hostCache) get(host string, now time.Time) (serverRecord, bool, uint64) {
	c.mu.Lock()
	defer c.mu.Unlock()
	entry, exists := c.entries[host]
	return entry.record, exists && entry.expires.After(now), c.epoch
}

func (c *hostCache) set(host string, record serverRecord, epoch uint64, now time.Time) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.epoch != epoch {
		return
	}
	if len(c.entries) >= 8192 {
		for key, entry := range c.entries {
			if !entry.expires.After(now) {
				c.remove(key)
			}
		}
		if len(c.entries) >= 8192 {
			return
		}
	}
	c.remove(host)
	c.entries[host] = hostEntry{record: record, expires: now.Add(15 * time.Second)}
	if record.Server != nil {
		id := record.Server.Id
		if c.byServer[id] == nil {
			c.byServer[id] = make(map[string]struct{})
		}
		c.byServer[id][host] = struct{}{}
	}
}

func (s *Service) lookupHost(ctx context.Context, host string) (serverRecord, error) {
	now := s.now()
	record, hit, epoch := s.hostCache.get(host, now)
	if hit {
		return record, nil
	}
	err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		record, err = hostServer(tx, host)
		return err
	})
	if err == nil {
		s.hostCache.set(host, record, epoch, now)
	}
	return record, err
}

func hostServer(tx transaction, host string) (serverRecord, error) {
	domain, found, err := tx.get(hostnames, host)
	if err != nil || !found {
		return serverRecord{}, err
	}
	var hostname hostnameRecord
	err = json.Unmarshal(domain.data, &hostname)
	if err != nil || !hostname.Verified {
		return serverRecord{}, err
	}
	record, found, err := get[serverRecord](tx, servers, domain.group)
	if err != nil || !found || record.Deleting {
		return serverRecord{}, err
	}
	record.Server, err = hydrateServer(tx, record)
	return record, err
}

const privateDeny = "<red>This server is private."

// ResolveHost resolves a verified hostname and optionally requests a wake.
func (s *Service) ResolveHost(ctx context.Context, req *connect.Request[v1.ResolveHostRequest]) (*connect.Response[v1.ResolveHostResponse], error) {
	msg := req.Msg
	host, ok := normalizeHost(msg.Hostname)
	if !ok {
		return connect.NewResponse(&v1.ResolveHostResponse{}), nil
	}
	player, err := optionalPlayerID(msg.PlayerUuid)
	if err != nil {
		return nil, err
	}
	record, err := s.lookupHost(ctx, host)
	if err != nil {
		return nil, err
	}
	if record.Server == nil {
		return connect.NewResponse(&v1.ResolveHostResponse{}), nil
	}
	if !allowsPlayer(record.Server, player) {
		return connect.NewResponse(&v1.ResolveHostResponse{DenyReason: privateDeny}), nil
	}
	now := s.now()
	source := wakeSource(record, player, msg.IsLogin, msg.IsPing, now, s.config.PingCooldown)
	if source != "" {
		staged := false
		err := s.store.Write(ctx, func(tx transaction) error {
			current, err := hostServer(tx, host)
			if err != nil {
				return err
			}
			record = current
			if record.Server == nil || !allowsPlayer(record.Server, player) {
				return nil
			}
			source := wakeSource(record, player, msg.IsLogin, msg.IsPing, s.now(), s.config.PingCooldown)
			if source == "" {
				return nil
			}
			staged = true
			return s.recordWake(tx, &record, source)
		})
		if err != nil {
			return nil, err
		}
		if record.Server == nil {
			return connect.NewResponse(&v1.ResolveHostResponse{}), nil
		}
		if !allowsPlayer(record.Server, player) {
			return connect.NewResponse(&v1.ResolveHostResponse{DenyReason: privateDeny}), nil
		}
		if staged {
			s.hostCache.invalidate(record.Server.Id)
			now = s.now()
		}
	}
	result := &v1.ResolveHostResponse{Server: record.Server}
	switch result.Server.Phase {
	case pending, v1.ServerPhase_SERVER_PHASE_RESTORING, v1.ServerPhase_SERVER_PHASE_STARTING:
		result.Waking = true
	case hibernated:
		result.Waking = wakeInFlight(record, now)
	}
	if result.Waking || result.Server.Phase == hibernated {
		eta := cmp.Or(record.BootTime, s.config.DefaultBootTime)
		if result.Waking && !record.WakeRequestedAt.IsZero() {
			eta -= now.Sub(record.WakeRequestedAt)
		}
		result.EstimatedReadySeconds = int32(max(1, math.Ceil(eta.Seconds())))
	}
	return connect.NewResponse(result), nil
}

func wakeInFlight(record serverRecord, now time.Time) bool {
	return !record.WakeRequestedAt.IsZero() && now.Sub(record.WakeRequestedAt) < 5*time.Minute
}

func wakeSource(record serverRecord, player string, login, ping bool, now time.Time, cooldown time.Duration) string {
	if record.Server.Phase != hibernated || wakeInFlight(record, now) {
		return ""
	}
	if login {
		if isOwnerOrMember(record.Server, player) {
			return "login"
		}
		if allowsGuestWake(record.Server, player) && !guestWakeLimited(record, now, cooldown) {
			return "guest-login"
		}
		return ""
	}
	if ping && record.WakeOnPing && (record.LastPingWake.IsZero() || now.Sub(record.LastPingWake) >= cooldown) {
		return "ping"
	}
	return ""
}

func guestWakeLimited(record serverRecord, now time.Time, cooldown time.Duration) bool {
	return !record.LastGuestWake.IsZero() && now.Sub(record.LastGuestWake) < cooldown
}

func (s *Service) recordWake(tx transaction, record *serverRecord, source string) error {
	now := s.now()
	if wakeInFlight(*record, now) {
		return nil
	}
	record.WakeRequestedAt = now
	if source == "ping" {
		record.LastPingWake = now
	}
	if source == "guest-login" || source == "guest-start" {
		record.LastGuestWake = now
	}
	// Membership and routes are reconstructed from their own tables.
	stored := *record
	stored.Server = proto.CloneOf(record.Server)
	stored.Server.MemberUuids, stored.Server.Hostnames = nil, nil
	if err := saveServer(tx, stored); err != nil {
		return err
	}
	if err := put(tx, wakeEvents, wakeKey(record.Server.Id, now), record.Server.Id,
		wakeRecord{Requested: now, Source: source}); err != nil {
		return err
	}
	return stageOperation(tx, record.Server.Id, func(op *serverOperation) { op.Desired = api.DesiredRunning })
}

// AddCustomDomain reserves a hostname and returns its DNS verification settings.
func (s *Service) AddCustomDomain(ctx context.Context, req *connect.Request[v1.AddCustomDomainRequest]) (*connect.Response[v1.AddCustomDomainResponse], error) {
	player, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	host, ok := normalizeHost(req.Msg.Hostname)
	if !ok || len(host) > 239 || host == s.config.PlayDomain || strings.HasSuffix(host, "."+s.config.PlayDomain) {
		return nil, invalid("hostname must be a DNS name outside the play domain")
	}
	var token, target string
	err = s.store.Write(ctx, func(tx transaction) error {
		record, err := readServer(tx, req.Msg.Id)
		if err != nil {
			return err
		}
		server := record.Server
		if err := authorizeServer(ctx, server, player, false); err != nil {
			return err
		}
		if server.Slug == "" || server.Phase == terminated {
			return rpcError(connect.CodeFailedPrecondition, "server has no active dedicated hostname")
		}
		routes, err := scan[hostnameRecord](tx, hostnames, server.Id)
		if err != nil {
			return err
		}
		for _, route := range routes {
			if route.value.Dedicated {
				target = route.id
				break
			}
		}
		if target == "" {
			return rpcError(connect.CodeFailedPrecondition, "server has no dedicated hostname")
		}
		row, found, err := tx.get(hostnames, host)
		if err != nil {
			return err
		}
		if found {
			if row.group != server.Id {
				return rpcError(connect.CodeAlreadyExists, "hostname is already reserved")
			}
			domain, _, err := get[hostnameRecord](tx, hostnames, host)
			token, target = domain.Token, domain.Target
			return err
		}
		if identity(ctx).Role != "admin" {
			_, plan, err := playerPlan(tx, player)
			if err != nil {
				return err
			}
			if plan.CustomDomains <= 0 {
				return rpcError(connect.CodePermissionDenied, "custom domains require a higher plan")
			}
			count, err := customDomainCount(tx, player)
			if err != nil {
				return err
			}
			if count >= plan.CustomDomains {
				return rpcError(connect.CodeResourceExhausted, "plan custom domain limit reached")
			}
		}
		var secret [24]byte
		rand.Read(secret[:])
		token = base64.RawURLEncoding.EncodeToString(secret[:])
		return put(tx, hostnames, host, server.Id, hostnameRecord{Token: token, Target: target})
	})
	if err != nil {
		return nil, err
	}
	return connect.NewResponse(&v1.AddCustomDomainResponse{VerificationToken: token, CnameTarget: target}), nil
}

func customDomainCount(tx transaction, owner string) (int, error) {
	owned, err := scan[serverRecord](tx, servers, owner)
	if err != nil {
		return 0, err
	}
	var total int
	for _, server := range owned {
		domains, err := scan[hostnameRecord](tx, hostnames, server.id)
		if err != nil {
			return 0, err
		}
		for _, domain := range domains {
			if !domain.value.Dedicated {
				total++
			}
		}
	}
	return total, nil
}

type dnsResolver interface {
	LookupTXT(context.Context, string) ([]string, error)
	LookupAlias(context.Context, string) (string, error)
}

type dnsClient struct{}

func systemResolver() dnsResolver { return dnsClient{} }

func (dnsClient) LookupTXT(ctx context.Context, name string) ([]string, error) {
	return net.DefaultResolver.LookupTXT(ctx, name)
}

func (dnsClient) LookupAlias(ctx context.Context, host string) (string, error) {
	config, err := dns.ClientConfigFromFile("/etc/resolv.conf")
	if err != nil {
		return "", err
	}
	if len(config.Servers) == 0 {
		return "", errors.New("system DNS has no nameservers")
	}
	var query dns.Msg
	query.SetQuestion(dns.Fqdn(host), dns.TypeCNAME)
	udp := dns.Client{Timeout: 2 * time.Second}
	for _, server := range config.Servers {
		address := net.JoinHostPort(server, config.Port)
		var answer *dns.Msg
		answer, _, err = udp.ExchangeContext(ctx, &query, address)
		if err != nil {
			continue
		}
		if answer.Truncated {
			tcp := dns.Client{Net: "tcp", Timeout: 2 * time.Second}
			answer, _, err = tcp.ExchangeContext(ctx, &query, address)
			if err != nil {
				continue
			}
		}
		switch answer.Rcode {
		case dns.RcodeSuccess:
			for _, record := range answer.Answer {
				if cname, ok := record.(*dns.CNAME); ok && strings.EqualFold(cname.Hdr.Name, query.Question[0].Name) {
					return cname.Target, nil
				}
			}
			return "", nil
		case dns.RcodeNameError:
			return "", nil
		default:
			err = fmt.Errorf("DNS lookup returned %s", dns.RcodeToString[answer.Rcode])
		}
	}
	return "", err
}

func (s *Service) verifyDomains(ctx context.Context) error {
	var candidates []record[hostnameRecord]
	if err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		candidates, err = scan[hostnameRecord](tx, hostnames, pendingDomains)
		return err
	}); err != nil {
		return err
	}
	group, ctx := errgroup.WithContext(ctx)
	group.SetLimit(8)
	for _, candidate := range candidates {
		if ctx.Err() != nil {
			break
		}
		group.Go(func() error {
			return s.verifyDomain(ctx, candidate)
		})
	}
	return group.Wait()
}

func (s *Service) verifyDomain(ctx context.Context, candidate record[hostnameRecord]) error {
	verify, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	txt, err := s.resolve.LookupTXT(verify, "_nexus-verify."+candidate.id+".")
	if err != nil || !slices.Contains(txt, candidate.value.Token) {
		return nil
	}
	alias, err := s.resolve.LookupAlias(verify, candidate.id)
	target, ok := normalizeHost(alias)
	if err != nil || !ok || target != candidate.value.Target {
		return nil
	}
	changed := false
	err = s.store.Write(ctx, func(tx transaction) error {
		current, found, err := get[hostnameRecord](tx, hostnames, candidate.id)
		if err != nil || !found || current != candidate.value {
			return err
		}
		record, found, err := get[serverRecord](tx, servers, candidate.group)
		if err != nil || !found || record.Deleting || record.Server.Phase == terminated {
			return err
		}
		current.Verified = true
		if err := put(tx, hostnames, candidate.id, candidate.group, current); err != nil {
			return err
		}
		server, err := hydrateServer(tx, record)
		if err != nil {
			return err
		}
		changed = true
		return s.queueLifecycle(tx, server, server.Phase, "updated")
	})
	if err == nil && changed {
		s.hostCache.invalidate(candidate.group, candidate.id)
	}
	return err
}
