package controlplane

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
)

// slowDNS times out every lookup for an unproven claim after delay and
// answers the routes in alias immediately, counting lookups per hostname.
type slowDNS struct {
	delay time.Duration
	alias map[string]string
	mu    sync.Mutex
	txt   map[string]int
}

func (d *slowDNS) LookupTXT(ctx context.Context, name string) ([]string, error) {
	d.mu.Lock()
	if d.txt == nil {
		d.txt = make(map[string]int)
	}
	d.txt[strings.TrimSuffix(strings.TrimPrefix(name, "_nexus-verify."), ".")]++
	d.mu.Unlock()
	select {
	case <-time.After(d.delay):
		return nil, context.DeadlineExceeded
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func (d *slowDNS) LookupAlias(ctx context.Context, host string) (string, error) {
	if alias, ok := d.alias[host]; ok {
		return alias, nil
	}
	_, err := d.LookupTXT(ctx, host)
	return "", err
}

func (d *slowDNS) checks() (total int, perHost map[string]int) {
	d.mu.Lock()
	defer d.mu.Unlock()
	perHost = make(map[string]int, len(d.txt))
	for host, n := range d.txt {
		perHost[host] = n
		total += n
	}
	return total, perHost
}

func hostname(t *testing.T, s *Service, id string) hostnameRecord {
	t.Helper()
	var domain hostnameRecord
	must(t, s.store.Read(t.Context(), func(tx transaction) error {
		var found bool
		var err error
		domain, found, err = get[hostnameRecord](tx, hostnames, id)
		if err == nil && !found {
			err = fmt.Errorf("hostname %s is missing", id)
		}
		return err
	}))
	return domain
}

func TestPendingRetryBackoff(t *testing.T) {
	now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
	cases := []struct {
		failures int
		lease    time.Time
		want     time.Duration
	}{
		{failures: 0, want: time.Minute},
		{failures: 1, want: time.Minute},
		{failures: 2, want: 2 * time.Minute},
		{failures: 6, want: 32 * time.Minute},
		{failures: 7, want: time.Hour},
		{failures: 40, want: time.Hour},
		{failures: 3, lease: now.Add(3 * time.Minute), want: 3 * time.Minute},
		{failures: 9, lease: now.Add(-time.Minute), want: -time.Minute},
	}
	for _, tc := range cases {
		if got := pendingRetry(now, tc.failures, tc.lease).Sub(now); got != tc.want {
			t.Errorf("failures=%d lease=%v: retry after %v, want %v", tc.failures, tc.lease, got, tc.want)
		}
	}
}

// TestDomainWorkerRevalidatesBehindTimingOutClaims files more than a hundred
// claims whose DNS checks all time out, plus one verified route that is due
// last by both check_after and id. The route must be revalidated in the first
// pass even when that pass runs out of budget, and every claim must be
// checked within a bounded number of passes, then back off.
func TestDomainWorkerRevalidatesBehindTimingOutClaims(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		var clock sync.Mutex
		s.now = func() time.Time {
			clock.Lock()
			defer clock.Unlock()
			return now
		}
		advance := func(d time.Duration) {
			clock.Lock()
			now = now.Add(d)
			clock.Unlock()
		}
		server := create(t, s, ownerID, "Busy", v1.Visibility_VISIBILITY_PUBLIC)
		target := server.Hostnames[0]
		const claims, route = 150, "zzz-route.example.net"
		must(t, s.store.Write(t.Context(), func(tx transaction) error {
			for i := range claims {
				if err := put(tx, hostnames, fmt.Sprintf("claim-%03d.example.net", i), server.Id, hostnameRecord{
					Token: "token", Target: target, ClaimedAt: now, LeaseUntil: now.Add(domainLease),
				}); err != nil {
					return err
				}
			}
			return put(tx, hostnames, route, server.Id, hostnameRecord{
				Verified: true, Target: target, VerifiedAt: now.Add(-domainRecheck), CheckAfter: now,
			})
		}))
		dns := &slowDNS{delay: 200 * time.Millisecond, alias: map[string]string{route: target + "."}}
		s.resolve = dns

		// A pass whose budget ends long before its pending batch finishes.
		budget, cancel := context.WithTimeout(t.Context(), 300*time.Millisecond)
		_ = s.verifyDomains(budget)
		cancel()
		if got := hostname(t, s, route); !got.CheckAfter.Equal(now.Add(domainRecheck)) || got.Failures != 0 {
			t.Fatalf("the due route was not revalidated in the first pass: %+v", got)
		}
		if total, _ := dns.checks(); total > domainPendingBatch {
			t.Fatalf("one pass checked %d claims, the cap is %d", total, domainPendingBatch)
		}

		// With a full budget every claim is checked within ceil(150/64) passes.
		dns.delay = 5 * time.Millisecond
		passes := 0
		for {
			before, _ := dns.checks()
			must(t, s.verifyDomains(t.Context()))
			after, _ := dns.checks()
			if after == before {
				break
			}
			if after-before > domainPendingBatch {
				t.Fatalf("pass %d checked %d claims", passes, after-before)
			}
			if passes++; passes > (claims+domainPendingBatch-1)/domainPendingBatch+1 {
				t.Fatal("the pending backlog did not drain in a bounded number of passes")
			}
		}
		_, perHost := dns.checks()
		for i := range claims {
			id := fmt.Sprintf("claim-%03d.example.net", i)
			got := hostname(t, s, id)
			if perHost[id] == 0 || got.Failures < 1 || !got.CheckAfter.After(now) {
				t.Fatalf("claim %s was not checked and backed off: checks=%d %+v", id, perHost[id], got)
			}
		}

		// Backoff doubles per failure up to an hour, so a claim that keeps timing
		// out is checked about once an hour while the route keeps its schedule.
		id := "claim-000.example.net"
		for range 10 {
			advance(hostname(t, s, id).CheckAfter.Sub(s.now()))
			for range 3 {
				must(t, s.verifyDomains(t.Context()))
			}
		}
		if got := hostname(t, s, id); got.CheckAfter.Sub(s.now()) != domainPendingMax {
			t.Fatalf("backoff after %d failures is %v, want %v", got.Failures, got.CheckAfter.Sub(s.now()), domainPendingMax)
		}
		if got := hostname(t, s, route); !got.Verified || got.Failures != 0 {
			t.Fatalf("route state drifted: %+v", got)
		}
	})
}

// failingStore fails the first n writes and passes everything else through.
type failingStore struct {
	Store
	failures atomic.Int32
}

func (f *failingStore) Write(ctx context.Context, fn func(transaction) error) error {
	if f.failures.Add(-1) >= 0 {
		return errors.New("injected write failure")
	}
	return f.Store.Write(ctx, fn)
}

func TestDomainWorkerWriteFailureDoesNotCancelPass(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
	s.now = func() time.Time { return now }
	server := create(t, s, ownerID, "Flaky", v1.Visibility_VISIBILITY_PUBLIC)
	const claims = 20
	must(t, s.store.Write(t.Context(), func(tx transaction) error {
		for i := range claims {
			if err := put(tx, hostnames, fmt.Sprintf("flaky-%02d.example.net", i), server.Id, hostnameRecord{
				Token: "token", Target: server.Hostnames[0], ClaimedAt: now, LeaseUntil: now.Add(domainLease),
			}); err != nil {
				return err
			}
		}
		return nil
	}))
	flaky := &failingStore{Store: s.store}
	flaky.failures.Store(1)
	s.store = flaky
	s.resolve = &slowDNS{delay: 10 * time.Millisecond}
	err := s.verifyDomains(t.Context())
	if err == nil || !strings.Contains(err.Error(), "injected write failure") {
		t.Fatalf("pass error = %v", err)
	}
	backedOff := 0
	for i := range claims {
		if hostname(t, s, fmt.Sprintf("flaky-%02d.example.net", i)).Failures == 1 {
			backedOff++
		}
	}
	if backedOff != claims-1 {
		t.Fatalf("%d of %d claims were updated after one write failed", backedOff, claims-1)
	}
	must(t, s.verifyDomains(t.Context()))
	for i := range claims {
		if got := hostname(t, s, fmt.Sprintf("flaky-%02d.example.net", i)); got.Failures != 1 {
			t.Fatalf("claim %d after the retry pass: %+v", i, got)
		}
	}
}

func TestPendingChallengesPerHostAreCapped(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }
		setPlan(t, s, ownerID, "plus")
		setPlan(t, s, friendID, "pro")
		const host = "contested.example.net"
		holder := create(t, s, ownerID, "Holder", v1.Visibility_VISIBILITY_PUBLIC)
		claim(t, s, holder, host)
		var challengers []*v1.Server
		for i := range domainChallengeLimit + 1 {
			challengers = append(challengers, create(t, s, friendID, fmt.Sprintf("Challenger %d", i), v1.Visibility_VISIBILITY_PUBLIC))
		}
		for _, server := range challengers[:domainChallengeLimit] {
			if reply := claim(t, s, server, host); !reply.Challenge {
				t.Fatalf("expected a challenge, got %v", reply)
			}
		}
		extra := connect.NewRequest(&v1.AddCustomDomainRequest{Id: challengers[domainChallengeLimit].Id, ActorUuid: friendID, Hostname: host})
		_, err := s.AddCustomDomain(lobby(t), extra)
		code(t, err, connect.CodeResourceExhausted)
		// Renewing an existing challenge is still allowed and resets its backoff.
		must(t, s.store.Write(t.Context(), func(tx transaction) error {
			key := challengeKey(host, challengers[0].Id)
			domain, _, err := get[hostnameRecord](tx, hostnames, key)
			if err != nil {
				return err
			}
			domain.Failures, domain.CheckAfter = 5, now.Add(time.Hour)
			return put(tx, hostnames, key, challengers[0].Id, domain)
		}))
		claim(t, s, challengers[0], host)
		if got := hostname(t, s, challengeKey(host, challengers[0].Id)); got.Failures != 0 || !got.CheckAfter.IsZero() {
			t.Fatalf("renewal did not reset the backoff: %+v", got)
		}
		// Once a challenge's lease lapses the worker releases it and another server may file one.
		must(t, s.store.Write(t.Context(), func(tx transaction) error {
			key := challengeKey(host, challengers[1].Id)
			domain, _, err := get[hostnameRecord](tx, hostnames, key)
			if err != nil {
				return err
			}
			domain.LeaseUntil = now.Add(-time.Second)
			return put(tx, hostnames, key, challengers[1].Id, domain)
		}))
		s.resolve = &slowDNS{delay: time.Millisecond}
		must(t, s.verifyDomains(t.Context()))
		if reply := claim(t, s, challengers[domainChallengeLimit], host); !reply.Challenge {
			t.Fatalf("expected a challenge after one was withdrawn, got %v", reply)
		}
	})
}
