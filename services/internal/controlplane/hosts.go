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
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/miekg/dns"
	"golang.org/x/net/idna"
	"golang.org/x/sync/errgroup"
	"google.golang.org/protobuf/proto"
	"google.golang.org/protobuf/types/known/timestamppb"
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

func (s *Service) lookupHost(ctx context.Context, host string, cacheable bool) (serverRecord, error) {
	now := s.now()
	record, hit, epoch := s.hostCache.get(host, now)
	if cacheable && hit {
		return record, nil
	}
	err := s.store.Read(ctx, func(tx transaction) error {
		var err error
		record, err = hostServer(tx, host)
		return err
	})
	if cacheable && err == nil {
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
	if err != nil || !hostname.routable() {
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
	// Other replicas can revoke membership or change routes between pings and login.
	record, err := s.lookupHost(ctx, host, msg.IsPing && !msg.IsLogin && player == "")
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
	if record.OverQuota && source != "" && source != "login" {
		// Pings and guest logins trust the recorded pause, so that anonymous
		// traffic cannot force a write per request. An owner's or member's
		// login always rechecks the plan below.
		if source == "guest-login" {
			return connect.NewResponse(&v1.ResolveHostResponse{DenyReason: pausedDeny}), nil
		}
		source = ""
	}
	if source != "" {
		staged, paused := false, false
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
			if busy, err := s.hostingBusy(tx, record.Server.Id); err != nil || busy {
				return err
			}
			// A login or ping only wakes a world its owner's current plan covers.
			if paused, err = s.overQuota(ctx, tx, &record); err != nil || paused {
				return err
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
		if staged || paused {
			s.hostCache.invalidate(record.Server.Id)
			now = s.now()
		}
		if paused && msg.IsLogin {
			return connect.NewResponse(&v1.ResolveHostResponse{DenyReason: pausedDeny}), nil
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
	projectOverQuota(stored.Server, false)
	if err := saveServer(tx, stored); err != nil {
		return err
	}
	if err := put(tx, wakeEvents, wakeKey(record.Server.Id, now), record.Server.Id,
		wakeRecord{Requested: now, Source: source}); err != nil {
		return err
	}
	return stageOperation(tx, record.Server.Id, func(op *serverOperation) { op.Desired = api.DesiredRunning })
}

const (
	// domainLease bounds an unverified claim. Requesting the domain again renews it.
	domainLease = 72 * time.Hour
	// domainRecheck is the interval between revalidations of a verified route.
	domainRecheck = 6 * time.Hour
	// domainRetry spaces the checks that follow a failed or inconclusive revalidation.
	domainRetry = time.Hour
	// domainFailures is the number of consecutive definitive failures that unverify a route.
	domainFailures = 3
	// domainPendingMin and domainPendingMax bound the exponential backoff between
	// DNS checks of an unproven claim or challenge. Renewing the lease resets it.
	domainPendingMin = time.Minute
	domainPendingMax = time.Hour
	// domainRevalidateBatch and domainPendingBatch cap the verified routes and the
	// unproven claims one verification pass handles. Verified routes have their
	// own share so pending claims can never crowd out their revalidation.
	domainRevalidateBatch = 32
	domainPendingBatch    = 64
	// domainWorkers is the number of concurrent DNS checks in one pass. With 5s
	// lookups a full pass needs about (32+64)/16*5s = 30s of its one-minute budget.
	domainWorkers = 16
	// domainLookupTimeout bounds the DNS lookups of one check.
	domainLookupTimeout = 5 * time.Second
	// domainChallengeLimit caps concurrent pending challenges against one hostname.
	domainChallengeLimit = 4
)

// pendingRetry returns when an unproven claim with the given number of
// consecutive failed checks is next checked: exponential backoff from
// domainPendingMin to domainPendingMax, never later than the lease end so an
// abandoned claim is released on time.
func pendingRetry(now time.Time, failures int, lease time.Time) time.Time {
	delay := domainPendingMax
	if shift := failures - 1; shift < 16 {
		delay = min(domainPendingMin<<max(shift, 0), domainPendingMax)
	}
	next := now.Add(delay)
	if !lease.IsZero() && lease.Before(next) {
		return lease
	}
	return next
}

// challengeKey names a claim on a hostname that another server currently
// holds. '#' cannot occur in a hostname, so a challenge never routes.
func challengeKey(host, serverID string) string { return host + "#" + serverID }

// claimHost splits a hostname row ID into its hostname and whether it is a challenge.
func claimHost(id string) (host string, challenge bool) {
	host, _, challenge = strings.Cut(id, "#")
	return host, challenge
}

// AddCustomDomain reserves a hostname and returns its DNS verification settings.
//
// An unverified claim holds the hostname for domainLease. When another server
// already holds the hostname, the request becomes a challenge: whichever claim
// DNS currently proves owns the route, so a stale holder cannot keep a domain
// from the party that controls its DNS.
func (s *Service) AddCustomDomain(ctx context.Context, req *connect.Request[v1.AddCustomDomainRequest]) (*connect.Response[v1.AddCustomDomainResponse], error) {
	player, err := actor(ctx, req.Msg.ActorUuid)
	if err != nil {
		return nil, err
	}
	host, ok := normalizeHost(req.Msg.Hostname)
	if !ok || len(host) > 239 || host == s.config.PlayDomain || strings.HasSuffix(host, "."+s.config.PlayDomain) {
		return nil, invalid("hostname must be a DNS name outside the play domain")
	}
	administrator := identity(ctx).Role == "admin"
	var token, target string
	var lease time.Time
	challenged := false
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
		now := s.now().UTC()
		key := host
		row, found, err := tx.get(hostnames, key)
		if err != nil {
			return err
		}
		if found && row.group != server.Id {
			var holder hostnameRecord
			if err := json.Unmarshal(row.data, &holder); err != nil {
				return err
			}
			if !holder.Verified && leaseExpired(holder, now) {
				// The earlier claim was abandoned. This one replaces it below.
				if err := tx.remove(hostnames, key); err != nil {
					return err
				}
				found = false
			} else {
				key = challengeKey(host, server.Id)
				if row, found, err = tx.get(hostnames, key); err != nil {
					return err
				}
			}
		}
		if !found && key == host {
			// The name is free. An earlier challenge by this server becomes the claim.
			challenge := challengeKey(host, server.Id)
			if row, found, err = tx.get(hostnames, challenge); err != nil {
				return err
			}
			if found {
				if err := tx.remove(hostnames, challenge); err != nil {
					return err
				}
			}
		}
		if found {
			var domain hostnameRecord
			if err := json.Unmarshal(row.data, &domain); err != nil {
				return err
			}
			token, target = domain.Token, domain.Target
			_, challenged = claimHost(key)
			if domain.Verified {
				return nil
			}
			domain.LeaseUntil = now.Add(domainLease)
			lease = domain.LeaseUntil
			if domain.ClaimedAt.IsZero() {
				domain.ClaimedAt = now
			}
			// Renewing usually follows a DNS change, so check again on the next pass.
			domain.CheckAfter, domain.Failures = time.Time{}, 0
			return put(tx, hostnames, key, server.Id, domain)
		}
		if host, challenge := claimHost(key); challenge {
			pending, err := countChallenges(tx, host)
			if err != nil {
				return err
			}
			if pending >= domainChallengeLimit {
				return rpcError(connect.CodeResourceExhausted, "too many servers are already challenging this hostname; try again after a challenge expires")
			}
		}
		if !administrator {
			owner := server.OwnerUuid
			_, plan, err := playerPlan(tx, owner)
			if err != nil {
				return err
			}
			if plan.CustomDomains <= 0 {
				return rpcError(connect.CodePermissionDenied, "custom domains require a higher plan")
			}
			count, err := customDomainCount(tx, owner)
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
		_, challenged = claimHost(key)
		lease = now.Add(domainLease)
		return put(tx, hostnames, key, server.Id, hostnameRecord{
			Token: token, Target: target, ClaimedAt: now, LeaseUntil: now.Add(domainLease), PlanExempt: administrator,
		})
	})
	if err != nil {
		return nil, err
	}
	response := &v1.AddCustomDomainResponse{VerificationToken: token, CnameTarget: target, Challenge: challenged}
	if !lease.IsZero() {
		response.LeaseExpiresAt = timestamppb.New(lease)
	}
	return connect.NewResponse(response), nil
}

// leaseExpired reports whether an unverified claim has outlived its lease.
// Claims recorded before leases existed start theirs at the next verification pass.
func leaseExpired(domain hostnameRecord, now time.Time) bool {
	return !domain.LeaseUntil.IsZero() && !domain.LeaseUntil.After(now)
}

// customDomainCount counts the owner's reserved custom domains, including
// unverified claims and challenges. Servers being deleted no longer count.
func customDomainCount(tx transaction, owner string) (int, error) {
	owned, err := scan[serverRecord](tx, servers, owner)
	if err != nil {
		return 0, err
	}
	var total int
	for _, server := range owned {
		if server.value.Deleting {
			continue
		}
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

// verifyDomains checks unverified claims and revalidates verified routes that are due.
func (s *Service) verifyDomains(ctx context.Context) error {
	var candidates []record[hostnameRecord]
	if err := s.store.Read(ctx, func(tx transaction) error {
		rows, err := tx.dueDomains(s.now())
		if err != nil {
			return err
		}
		for _, r := range rows {
			item := record[hostnameRecord]{id: r.id, group: r.group}
			if err := json.Unmarshal(r.data, &item.value); err != nil {
				return fmt.Errorf("decode hostname %s: %w", r.id, err)
			}
			candidates = append(candidates, item)
		}
		return nil
	}); err != nil {
		return err
	}
	// Verified routes are dispatched before any pending claim, so a pass that
	// runs out of budget still revalidates them. Each check succeeds or fails on
	// its own: no shared cancellation, so one failed write never aborts the pass.
	slices.SortStableFunc(candidates, func(a, b record[hostnameRecord]) int {
		return boolRank(b.value.Verified) - boolRank(a.value.Verified)
	})
	var group errgroup.Group
	group.SetLimit(domainWorkers)
	var mu sync.Mutex
	var failures []error
	for _, candidate := range candidates {
		if ctx.Err() != nil {
			break
		}
		group.Go(func() error {
			var err error
			if candidate.value.Verified {
				err = s.revalidateDomain(ctx, candidate)
			} else {
				err = s.verifyDomain(ctx, candidate)
			}
			if err != nil {
				mu.Lock()
				failures = append(failures, fmt.Errorf("hostname %s: %w", candidate.id, err))
				mu.Unlock()
			}
			return nil
		})
	}
	group.Wait()
	return errors.Join(failures...)
}

func boolRank(value bool) int {
	if value {
		return 1
	}
	return 0
}

// aliasState is the outcome of comparing a hostname's CNAME with its expected target.
type aliasState int

const (
	aliasUnknown aliasState = iota // the lookup failed, which proves nothing
	aliasMatches
	aliasDiffers
)

func (s *Service) aliasState(ctx context.Context, host, target string) aliasState {
	alias, err := s.resolve.LookupAlias(ctx, host)
	if err != nil {
		return aliasUnknown
	}
	if resolved, ok := normalizeHost(alias); ok && resolved == target {
		return aliasMatches
	}
	return aliasDiffers
}

// sameClaim compares stored claims without depending on time zone representation.
func sameClaim(a, b hostnameRecord) bool {
	return a.Verified == b.Verified && a.Dedicated == b.Dedicated && a.Token == b.Token && a.Target == b.Target &&
		a.PlanBlocked == b.PlanBlocked && a.PlanExempt == b.PlanExempt && a.Failures == b.Failures &&
		a.ClaimedAt.Equal(b.ClaimedAt) && a.LeaseUntil.Equal(b.LeaseUntil) &&
		a.VerifiedAt.Equal(b.VerifiedAt) && a.CheckAfter.Equal(b.CheckAfter)
}

// updateClaim applies a change to a claim that is still as the worker read it.
// The change returns false to remove the claim.
func (s *Service) updateClaim(ctx context.Context, candidate record[hostnameRecord], notify bool, change func(*hostnameRecord) bool) error {
	changed := false
	err := s.store.Write(ctx, func(tx transaction) error {
		current, found, err := get[hostnameRecord](tx, hostnames, candidate.id)
		if err != nil || !found || !sameClaim(current, candidate.value) {
			return err
		}
		if change(&current) {
			err = put(tx, hostnames, candidate.id, candidate.group, current)
		} else {
			err = tx.remove(hostnames, candidate.id)
		}
		if err != nil || !notify {
			return err
		}
		record, found, err := get[serverRecord](tx, servers, candidate.group)
		if err != nil || !found || record.Deleting {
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

// verifyDomain promotes an unverified claim once DNS shows both proofs, and
// removes it when its lease runs out first.
func (s *Service) verifyDomain(ctx context.Context, candidate record[hostnameRecord]) error {
	now := s.now().UTC()
	claim := candidate.value
	if leaseExpired(claim, now) {
		return s.updateClaim(ctx, candidate, false, func(*hostnameRecord) bool { return false })
	}
	host, _ := claimHost(candidate.id)
	proven := false
	if !claim.PlanBlocked {
		verify, cancel := context.WithTimeout(ctx, domainLookupTimeout)
		defer cancel()
		txt, err := s.resolve.LookupTXT(verify, "_nexus-verify."+host+".")
		proven = err == nil && slices.Contains(txt, claim.Token) && s.aliasState(verify, host, claim.Target) == aliasMatches
	}
	if !proven {
		if !claim.PlanBlocked {
			domainProofFailures.WithLabelValues("claim").Inc()
		}
		// Back off so unproven claims cannot monopolize the worker.
		return s.updateClaim(ctx, candidate, false, func(current *hostnameRecord) bool {
			if current.LeaseUntil.IsZero() {
				// A claim from before leases existed starts its lease now.
				current.ClaimedAt, current.LeaseUntil = now, now.Add(domainLease)
			}
			current.Failures++
			current.CheckAfter = pendingRetry(now, current.Failures, current.LeaseUntil)
			return true
		})
	}
	return s.promoteClaim(ctx, candidate, host, now)
}

// promoteClaim routes the hostname to the claim that DNS just proved. A proven
// challenge replaces the previous holder, whose own proof can no longer hold
// because the hostname's CNAME names a single target.
func (s *Service) promoteClaim(ctx context.Context, candidate record[hostnameRecord], host string, now time.Time) error {
	invalidate := []string{candidate.group}
	changed := false
	err := s.store.Write(ctx, func(tx transaction) error {
		current, found, err := get[hostnameRecord](tx, hostnames, candidate.id)
		if err != nil || !found || !sameClaim(current, candidate.value) {
			return err
		}
		record, found, err := get[serverRecord](tx, servers, candidate.group)
		if err != nil || !found || record.Deleting || record.Server.Phase == terminated {
			return err
		}
		var previous *serverRecord
		if candidate.id != host {
			holder, held, err := tx.get(hostnames, host)
			if err != nil {
				return err
			}
			if held && holder.group != candidate.group {
				if displaced, found, err := get[serverRecord](tx, servers, holder.group); err != nil {
					return err
				} else if found && !displaced.Deleting {
					previous = &displaced
				}
			}
			if err := tx.remove(hostnames, candidate.id); err != nil {
				return err
			}
		}
		current.Verified, current.VerifiedAt, current.CheckAfter = true, now, now.Add(domainRecheck)
		current.Failures, current.LeaseUntil = 0, time.Time{}
		if err := put(tx, hostnames, host, candidate.group, current); err != nil {
			return err
		}
		changed = true
		for _, affected := range []*serverRecord{&record, previous} {
			if affected == nil {
				continue
			}
			server, err := hydrateServer(tx, *affected)
			if err != nil {
				return err
			}
			if err := s.queueLifecycle(tx, server, server.Phase, "updated"); err != nil {
				return err
			}
			invalidate = append(invalidate, server.Id)
		}
		// The plan may have changed since the claim was made.
		result, err := s.reconcileEntitlements(ctx, tx, record.Server.OwnerUuid)
		invalidate = append(invalidate, result.changed...)
		return err
	})
	if err == nil && changed {
		for _, server := range invalidate {
			s.hostCache.invalidate(server, host)
		}
	}
	return err
}

// revalidateDomain confirms that a verified hostname still aliases its server.
// After domainFailures consecutive definitive mismatches the route stops
// resolving and becomes an unverified claim with a fresh lease.
func (s *Service) revalidateDomain(ctx context.Context, candidate record[hostnameRecord]) error {
	now := s.now().UTC()
	host, _ := claimHost(candidate.id)
	verify, cancel := context.WithTimeout(ctx, domainLookupTimeout)
	defer cancel()
	state := s.aliasState(verify, host, candidate.value.Target)
	if state == aliasDiffers {
		domainProofFailures.WithLabelValues("revalidation").Inc()
	}
	demote := state == aliasDiffers && candidate.value.Failures+1 >= domainFailures
	return s.updateClaim(ctx, candidate, demote, func(current *hostnameRecord) bool {
		switch {
		case state == aliasMatches:
			current.Failures, current.CheckAfter = 0, now.Add(domainRecheck)
		case demote:
			current.Verified, current.VerifiedAt, current.CheckAfter = false, time.Time{}, time.Time{}
			current.Failures, current.LeaseUntil = 0, now.Add(domainLease)
		case state == aliasDiffers:
			current.Failures++
			current.CheckAfter = now.Add(domainRetry)
		default:
			current.CheckAfter = now.Add(domainRetry)
		}
		return true
	})
}
