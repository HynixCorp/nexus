package controlplane

import (
	"context"
	"slices"
	"strings"
	"testing"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	metav1 "k8s.io/apimachinery/pkg/apis/meta/v1"
)

func resolve(t *testing.T, s *Service, host, player string, ping, login bool) *v1.ResolveHostResponse {
	t.Helper()
	reply, err := s.ResolveHost(asRole(t.Context(), "proxy", "proxy:test"), connect.NewRequest(&v1.ResolveHostRequest{
		Hostname: host, PlayerUuid: player, IsPing: ping, IsLogin: login,
	}))
	must(t, err)
	return reply.Msg
}

func stopAndHibernate(t *testing.T, s *Service, id string) {
	t.Helper()
	_, err := s.StopServer(lobby(t), connect.NewRequest(&v1.StopServerRequest{Id: id, ActorUuid: ownerID}))
	must(t, err)
	phase(t, s, id, api.MinecraftServerStatus{Phase: api.PhaseHibernated})
}

func TestResolveHostWakeAndBootEstimate(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	now := time.Date(2026, 12, 1, 10, 0, 0, 0, time.UTC)
	s.now = func() time.Time { return now }
	server := create(t, s, ownerID, "Sleeping", v1.Visibility_VISIBILITY_PUBLIC)
	host := strings.ToUpper(server.Hostnames[0]) + "."
	stopAndHibernate(t, s, server.Id)
	for _, name := range []string{"127.0.0.1", "0x7f.0.0.1", "::1", "missing.play.example.test", "bad..example.test"} {
		if reply := resolve(t, s, name, "", true, false); reply.Server != nil || reply.Waking {
			t.Fatalf("%q unexpectedly resolved to %v", name, reply)
		}
	}

	reply := resolve(t, s, host, "", true, false)
	if !reply.Waking || reply.Server.GetPhase() != hibernated || reply.EstimatedReadySeconds != 30 {
		t.Fatalf("ping wake = %v", reply)
	}
	if desired := kubeServer(t, s, server.Id).Spec.Lifecycle.DesiredState; desired != api.DesiredHibernated {
		t.Fatalf("proxy should return before Kubernetes write; got %s", desired)
	}
	must(t, s.applyPending(t.Context()))
	if desired := kubeServer(t, s, server.Id).Spec.Lifecycle.DesiredState; desired != api.DesiredRunning {
		t.Fatalf("wake operation didn't run: %s", desired)
	}
	now = now.Add(5 * time.Second)
	phase(t, s, server.Id, api.MinecraftServerStatus{Phase: api.PhaseStarting})
	reply = resolve(t, s, host, "", true, false)
	if !reply.Waking || reply.EstimatedReadySeconds != 25 {
		t.Fatalf("starting ETA = %v", reply)
	}
	now = now.Add(13 * time.Second)
	activity := metav1.NewTime(now)
	phase(t, s, server.Id, api.MinecraftServerStatus{
		Phase: api.PhaseReady, PodIP: "10.0.0.20", Port: 25565, Players: 2, ReadyTime: &activity, LastActivityTime: &activity,
	})
	reply = resolve(t, s, host, "", true, false)
	if reply.Waking || reply.Server.GetAddress().GetHost() != "10.0.0.20" ||
		reply.Server.GetOnlinePlayers() != 2 || !reply.Server.GetLastActiveAt().AsTime().Equal(now) {
		t.Fatalf("ready route = %v", reply)
	}

	now = now.Add(2 * time.Second)
	stopAndHibernate(t, s, server.Id)
	reply = resolve(t, s, host, "", true, false)
	if reply.Waking || reply.EstimatedReadySeconds != 18 {
		t.Fatalf("cooldown should prevent ping wake and retain the observed ETA: %v", reply)
	}
	reply = resolve(t, s, host, otherID, true, true)
	if !reply.Waking || reply.EstimatedReadySeconds != 18 {
		t.Fatalf("authorized login should bypass ping cooldown: %v", reply)
	}
}

func TestResolveHostEnforcesPrivateMembershipAndWakePolicy(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	server := create(t, s, ownerID, "Private", v1.Visibility_VISIBILITY_PRIVATE)
	stopAndHibernate(t, s, server.Id)
	cr := kubeServer(t, s, server.Id)
	cr.Spec.Lifecycle.WakeOnPing = false
	must(t, s.kube.Update(t.Context(), cr))
	must(t, s.observeServer(t.Context(), cr))
	host := server.Hostnames[0]
	for _, test := range []struct {
		player                      string
		ping, login, denied, waking bool
	}{
		{ping: true, denied: true},
		{player: otherID, login: true, denied: true},
		{player: ownerID, ping: true},
	} {
		reply := resolve(t, s, host, test.player, test.ping, test.login)
		if (reply.DenyReason != "") != test.denied || reply.Waking != test.waking {
			t.Fatalf("%+v returned %v", test, reply)
		}
	}
	_, err := s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
		Id: server.Id, ActorUuid: ownerID, AddMemberUuids: []string{friendID},
	}))
	must(t, err)
	reply := resolve(t, s, host, friendID, false, true)
	if reply.DenyReason != "" || !reply.Waking {
		t.Fatalf("member login did not wake the server: %v", reply)
	}
	_, err = s.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
		Id: server.Id, ActorUuid: ownerID, RemoveMemberUuids: []string{friendID},
	}))
	must(t, err)
	reply = resolve(t, s, host, friendID, false, true)
	if reply.DenyReason == "" || reply.Waking {
		t.Fatalf("removed member should be denied immediately: %v", reply)
	}
}

type testDNS struct {
	verifiedName, token, alias string
}

func (dns testDNS) LookupTXT(_ context.Context, name string) ([]string, error) {
	if name == dns.verifiedName {
		return []string{dns.token}, nil
	}
	return nil, nil
}

func (dns testDNS) LookupAlias(context.Context, string) (string, error) { return dns.alias, nil }

func TestCustomDomainRequiresBothProofsAndInvalidatesCache(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	server := create(t, s, ownerID, "Domain", v1.Visibility_VISIBILITY_PUBLIC)
	host := "minecraft.example.net"
	req := connect.NewRequest(&v1.AddCustomDomainRequest{
		Id: server.Id, ActorUuid: ownerID, Hostname: strings.ToUpper(host) + ".",
	})
	_, err := s.AddCustomDomain(lobby(t), req)
	code(t, err, connect.CodePermissionDenied)
	must(t, s.store.Write(t.Context(), func(tx transaction) error {
		return put(tx, players, ownerID, "plus", &v1.PlayerProfile{Uuid: ownerID, Plan: "plus"})
	}))
	challenge, err := s.AddCustomDomain(lobby(t), req)
	must(t, err)
	again, err := s.AddCustomDomain(lobby(t), req)
	must(t, err)
	if challenge.Msg.VerificationToken == "" || again.Msg.VerificationToken != challenge.Msg.VerificationToken ||
		challenge.Msg.CnameTarget != server.Hostnames[0] {
		t.Fatalf("unexpected challenge %v, retry %v", challenge.Msg, again.Msg)
	}
	if reply := resolve(t, s, host, "", false, false); reply.Server != nil {
		t.Fatalf("unverified route should be unknown, got %v", reply)
	}
	for _, dns := range []testDNS{
		{verifiedName: "_nexus-verify." + host + ".", token: challenge.Msg.VerificationToken, alias: "other.example.net."},
		{verifiedName: "_nexus-verify." + host + ".", token: "wrong", alias: challenge.Msg.CnameTarget + "."},
	} {
		s.resolve = dns
		must(t, s.verifyDomains(t.Context()))
		if reply := resolve(t, s, host, "", false, false); reply.Server != nil {
			t.Fatalf("incomplete proof enabled route: %v", reply)
		}
	}
	s.resolve = testDNS{
		verifiedName: "_nexus-verify." + host + ".", token: challenge.Msg.VerificationToken,
		alias: challenge.Msg.CnameTarget + ".",
	}
	must(t, s.verifyDomains(t.Context()))
	if reply := resolve(t, s, host, "", false, false); reply.Server != nil {
		t.Fatalf("a claim that just failed was rechecked before its backoff: %v", reply)
	}
	// Renewing the lease, as the dashboard does after a DNS change, resets the backoff.
	_, err = s.AddCustomDomain(lobby(t), req)
	must(t, err)
	must(t, s.verifyDomains(t.Context()))
	route := resolve(t, s, host, "", false, false)
	if route.Server.GetId() != server.Id || !slices.Contains(route.Server.Hostnames, host) {
		t.Fatalf("verified domain did not resolve: %v", route)
	}
}

func TestGuestStartSharesLoginCooldown(t *testing.T) {
	t.Parallel()
	s, _ := testService(t)
	now := time.Now()
	s.now = func() time.Time { return now }
	server := create(t, s, ownerID, "Community", v1.Visibility_VISIBILITY_UNLISTED)
	start := func(player string) error {
		_, err := s.StartServer(lobby(t), connect.NewRequest(&v1.StartServerRequest{Id: server.Id, ActorUuid: player}))
		return err
	}

	stopAndHibernate(t, s, server.Id)
	must(t, start(otherID))
	must(t, start(otherID))
	if desired := kubeServer(t, s, server.Id).Spec.Lifecycle.DesiredState; desired != api.DesiredRunning {
		t.Fatalf("guest start left desired state %s", desired)
	}
	now = now.Add(time.Second)
	stopAndHibernate(t, s, server.Id)
	code(t, start(friendID), connect.CodeResourceExhausted)
	if resolve(t, s, server.Hostnames[0], friendID, false, true).Waking {
		t.Fatal("login bypassed the guest cooldown")
	}
	must(t, start(ownerID))
	now = now.Add(s.config.PingCooldown)
	stopAndHibernate(t, s, server.Id)
	if !resolve(t, s, server.Hostnames[0], otherID, false, true).Waking {
		t.Fatal("login did not wake after cooldown")
	}
	now = now.Add(time.Second)
	stopAndHibernate(t, s, server.Id)
	code(t, start(friendID), connect.CodeResourceExhausted)
}

func TestGuestStartVisibilityAndOptOut(t *testing.T) {
	t.Parallel()
	for _, test := range []struct {
		name       string
		visibility v1.Visibility
		optOut     bool
		allowed    bool
	}{
		{"public", v1.Visibility_VISIBILITY_PUBLIC, false, true},
		{"unlisted", v1.Visibility_VISIBILITY_UNLISTED, false, true},
		{"private", v1.Visibility_VISIBILITY_PRIVATE, false, false},
		{"disabled", v1.Visibility_VISIBILITY_PUBLIC, true, false},
	} {
		t.Run(test.name, func(t *testing.T) {
			s, _ := testService(t)
			server := create(t, s, ownerID, test.name, test.visibility)
			stopAndHibernate(t, s, server.Id)
			if test.optOut {
				must(t, s.store.Write(t.Context(), func(tx transaction) error {
					record, err := readServer(tx, server.Id)
					if err != nil {
						return err
					}
					record.Server.Settings["wakeOnJoin"] = "false"
					return saveServer(tx, record)
				}))
			}
			_, err := s.StartServer(lobby(t), connect.NewRequest(&v1.StartServerRequest{Id: server.Id}))
			code(t, err, connect.CodeInvalidArgument)
			_, err = s.StartServer(lobby(t), connect.NewRequest(&v1.StartServerRequest{Id: server.Id, ActorUuid: otherID}))
			if test.allowed {
				must(t, err)
			} else {
				code(t, err, connect.CodePermissionDenied)
			}
			_, err = s.StopServer(lobby(t), connect.NewRequest(&v1.StopServerRequest{Id: server.Id, ActorUuid: otherID}))
			code(t, err, connect.CodePermissionDenied)
		})
	}
}

func TestLoginUsesCurrentMembershipAcrossReplicas(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		writer, _ := testServiceWith(t, store)
		reader, _ := testServiceWith(t, store)
		world := create(t, writer, ownerID, "Private", v1.Visibility_VISIBILITY_PRIVATE)
		phase(t, writer, world.Id, api.MinecraftServerStatus{Phase: api.PhaseReady, PodIP: "10.0.0.20", Port: 25565})
		_, err := writer.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
			Id: world.Id, ActorUuid: ownerID, AddMemberUuids: []string{friendID},
		}))
		must(t, err)
		host := world.Hostnames[0]
		if reply := resolve(t, reader, host, friendID, false, true); reply.Server.GetAddress() == nil {
			t.Fatal("member did not receive a ready route")
		}
		_, err = writer.UpdateServer(lobby(t), connect.NewRequest(&v1.UpdateServerRequest{
			Id: world.Id, ActorUuid: ownerID, RemoveMemberUuids: []string{friendID},
		}))
		must(t, err)
		if reply := resolve(t, reader, host, friendID, false, true); reply.DenyReason == "" || reply.Server != nil {
			t.Fatal("login used revoked membership from another replica's cache")
		}
	})
}
