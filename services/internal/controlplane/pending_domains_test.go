package controlplane

import (
	"testing"
	"time"

	v1 "github.com/InfinityZ25/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

// TestPendingDomainsReportClaimState checks that AddCustomDomain reports the
// lease and challenge state and that the owner's server view lists every claim
// that does not route yet, while broadcasts and public projections omit them.
func TestPendingDomainsReportClaimState(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, bus := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }
		dns := new(zoneDNS)
		s.resolve = dns
		setPlan(t, s, ownerID, "plus")
		setPlan(t, s, friendID, "plus")
		first := create(t, s, ownerID, "First", v1.Visibility_VISIBILITY_PUBLIC)
		second := create(t, s, friendID, "Second", v1.Visibility_VISIBILITY_PUBLIC)
		pending := func(owner, id string) map[string]*v1.PendingDomain {
			t.Helper()
			result := make(map[string]*v1.PendingDomain)
			for _, domain := range ownedServers(t, s, owner)[id].GetPendingDomains() {
				result[domain.Hostname] = domain
			}
			return result
		}

		const held, contested = "held.example.net", "contested.example.net"
		reply := claim(t, s, first, held)
		if reply.Challenge || !reply.LeaseExpiresAt.AsTime().Equal(now.Add(domainLease)) {
			t.Fatalf("new claim reply = %v", reply)
		}
		claim(t, s, first, contested)
		challenge := claim(t, s, second, contested)
		if !challenge.Challenge || challenge.LeaseExpiresAt == nil {
			t.Fatalf("challenge reply = %v", challenge)
		}

		// Renewing extends the lease and keeps the proof.
		now = now.Add(time.Hour)
		renewed := claim(t, s, first, held)
		if renewed.VerificationToken != reply.VerificationToken || !renewed.LeaseExpiresAt.AsTime().Equal(now.Add(domainLease)) {
			t.Fatalf("renewed claim reply = %v", renewed)
		}

		mine := pending(ownerID, first.Id)
		if len(mine) != 2 || mine[held].VerificationToken != reply.VerificationToken ||
			mine[held].CnameTarget != first.Hostnames[0] || mine[held].Challenge || mine[held].Verified ||
			!mine[held].LeaseExpiresAt.AsTime().Equal(now.Add(domainLease)) {
			t.Fatalf("owner's pending domains = %v", mine)
		}
		theirs := pending(friendID, second.Id)
		if got := theirs[contested]; len(theirs) != 1 || got == nil || !got.Challenge ||
			got.VerificationToken != challenge.VerificationToken {
			t.Fatalf("challenger's pending domains = %v", theirs)
		}

		// A proven claim routes and leaves the pending list.
		dns.set(held, reply.VerificationToken, reply.CnameTarget+".")
		must(t, s.verifyDomains(t.Context()))
		verified := claim(t, s, first, held)
		if verified.LeaseExpiresAt != nil || verified.VerificationToken != reply.VerificationToken {
			t.Fatalf("verified claim reply = %v", verified)
		}
		if _, still := pending(ownerID, first.Id)[held]; still {
			t.Fatal("verified domain is still pending")
		}

		// A downgrade pauses the verified route; it returns as a plan-blocked pending domain.
		setPlan(t, s, ownerID, "free")
		paused := pending(ownerID, first.Id)[held]
		if paused == nil || !paused.Verified || !paused.PlanBlocked || paused.LeaseExpiresAt != nil {
			t.Fatalf("paused domain = %v", paused)
		}

		// Directory projections and lifecycle broadcasts never carry claims.
		if got := publicServer(ownedServers(t, s, ownerID)[first.Id]); len(got.PendingDomains) != 0 {
			t.Fatalf("public projection kept pending domains: %v", got.PendingDomains)
		}
		must(t, s.flushEvents(t.Context()))
		bus.mu.Lock()
		defer bus.mu.Unlock()
		for _, event := range bus.events {
			if event.Subject != lifecycleSubject {
				continue
			}
			var lifecycle v1.ServerLifecycleEvent
			must(t, proto.Unmarshal(event.Payload, &lifecycle))
			if len(lifecycle.Server.GetPendingDomains()) != 0 {
				t.Fatalf("lifecycle event carried pending domains: %v", lifecycle.Server.PendingDomains)
			}
		}
	})
}

// TestUpgradeChecksABlockedClaimAtOnce checks that a claim which backed off
// while the plan blocked it is looked up on the next verification pass after
// an upgrade, instead of after its accumulated backoff.
func TestUpgradeChecksABlockedClaimAtOnce(t *testing.T) {
	t.Parallel()
	stores(t, func(t *testing.T, store Store) {
		s, _ := testServiceWith(t, store)
		now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
		s.now = func() time.Time { return now }
		dns := new(zoneDNS)
		s.resolve = dns
		setPlan(t, s, ownerID, "plus")
		world := create(t, s, ownerID, "World", v1.Visibility_VISIBILITY_PUBLIC)
		const host = "blocked.example.net"
		reply := claim(t, s, world, host)
		stored := func() hostnameRecord {
			t.Helper()
			var domain hostnameRecord
			must(t, s.store.Read(t.Context(), func(tx transaction) error {
				var err error
				domain, _, err = get[hostnameRecord](tx, hostnames, host)
				return err
			}))
			return domain
		}

		setPlan(t, s, ownerID, "free")
		for pass := range 3 {
			if pass > 0 {
				now = stored().CheckAfter
			}
			must(t, s.verifyDomains(t.Context()))
		}
		if blocked := stored(); !blocked.PlanBlocked || blocked.Failures != 3 || !blocked.CheckAfter.After(now) {
			t.Fatalf("blocked claim did not back off: %+v", blocked)
		}

		setPlan(t, s, ownerID, "plus")
		if upgraded := stored(); upgraded.PlanBlocked || upgraded.Failures != 0 || !upgraded.CheckAfter.IsZero() {
			t.Fatalf("upgrade kept the blocked claim's backoff: %+v", upgraded)
		}
		dns.set(host, reply.VerificationToken, reply.CnameTarget+".")
		must(t, s.verifyDomains(t.Context()))
		if routed := stored(); !routed.Verified {
			t.Fatalf("the next pass after the upgrade did not verify the claim: %+v", routed)
		}
	})
}
