package controlplane

import (
	"slices"
	"testing"
	"time"

	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"google.golang.org/protobuf/proto"
)

func TestBatchedDirectoryRetainsPerServerRelations(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		const ready = v1.ServerPhase_SERVER_PHASE_READY
		a := serverRecord{Server: &v1.Server{Id: "alpha", Phase: ready}, OverQuota: true}
		b := serverRecord{Server: &v1.Server{Id: "beta", Phase: ready}}
		must(t, store.Write(t.Context(), func(tx transaction) error {
			for _, server := range []serverRecord{a, b} {
				if err := saveServer(tx, server); err != nil {
					return err
				}
			}
			for _, data := range []struct{ id, server string }{{"charlie", "alpha"}, {"adam", "alpha"}, {"bob", "beta"}} {
				if err := put(tx, serverMembers, data.server+":"+data.id, data.server, data.id); err != nil {
					return err
				}
			}
			if err := put(tx, hostnames, "a.example.test", "alpha", hostnameRecord{Verified: true}); err != nil {
				return err
			}
			return put(tx, hostnames, "b.example.test", "beta", hostnameRecord{Verified: false})
		}))

		must(t, store.Read(t.Context(), func(tx transaction) error {
			page, err := hydrateDirectoryPage(tx, []listedServer{{record: b}, {record: a}})
			if err != nil {
				return err
			}
			for i, row := range []serverRecord{b, a} {
				single, err := hydrateServer(tx, row)
				if err != nil {
					return err
				}
				if !proto.Equal(page[i], single) {
					t.Fatalf("page[%d] = %v, hydrateServer = %v", i, page[i], single)
				}
			}
			if !slices.Equal(page[1].MemberUuids, []string{"adam", "charlie"}) ||
				!slices.Equal(page[1].Hostnames, []string{"a.example.test"}) ||
				len(page[0].PendingDomains) != 1 || len(page[1].PendingDomains) != 0 {
				t.Fatalf("unexpected hydrated relations: %v", page)
			}
			return nil
		}))
	})
}

func TestBatchedMatchReadsRespectReadinessAndWaitingRoster(t *testing.T) {
	stores(t, func(t *testing.T, store Store) {
		s, bus := testServiceWith(t, store)
		now := time.Now()
		point := &v1.Address{Host: "127.0.0.1", Port: 25565}
		const ready = v1.ServerPhase_SERVER_PHASE_READY
		for _, id := range []string{"live", "stale", "draining", "deleting", "unknown"} {
			bus.live = append(bus.live, LiveServer{Event: &v1.ServerHeartbeatEvent{
				ServerId: id, Address: point, Kind: v1.ServerKind_SERVER_KIND_MINIGAME,
			}})
		}
		must(t, store.Write(t.Context(), func(tx transaction) error {
			for _, rec := range []serverRecord{
				{Server: &v1.Server{Id: "live", Address: point, Phase: ready}},
				{Server: &v1.Server{Id: "stale", Address: &v1.Address{Host: point.Host, Port: 25566}, Phase: ready}},
				{Server: &v1.Server{Id: "draining", Address: point, Phase: v1.ServerPhase_SERVER_PHASE_DRAINING}},
				{Server: &v1.Server{Id: "deleting", Address: point, Phase: ready}, Deleting: true},
			} {
				if err := saveServer(tx, rec); err != nil {
					return err
				}
			}
			return nil
		}))
		live, err := s.liveServers(t.Context())
		must(t, err)
		for _, server := range live {
			if server.Ready != (server.Event.ServerId == "live") {
				t.Fatalf("unexpected readiness for %s: %v", server.Event.ServerId, server.Ready)
			}
		}
		key := queueKey{"duels", "ranked", "test"}
		must(t, store.WriteMatches(t.Context(), func(tx transaction) error {
			rows := []storedTicket{
				{Game: key.game, Mode: key.mode, Region: key.region, Order: 1, Expires: now.Add(time.Minute),
					Players: []*v1.PlayerRef{{Uuid: ownerID}}},
				{Game: key.game, Mode: key.mode, Region: key.region, Order: 2, Expires: now.Add(-time.Second),
					Players: []*v1.PlayerRef{{Uuid: friendID}}},
				{Game: key.game, Mode: key.mode, Region: "elsewhere", Order: 3, Expires: now.Add(time.Minute),
					Players: []*v1.PlayerRef{{Uuid: otherID}}},
			}
			for _, row := range rows {
				if err := tx.insertMatchTicket(row.Players[0].Uuid, row); err != nil {
					return err
				}
			}
			return nil
		}))
		must(t, store.Read(t.Context(), func(tx transaction) error {
			ids, err := waitingPlayerIDs(tx, key.storeKey(), []*v1.PlayerRef{{Uuid: otherID}}, now)
			if err == nil && (len(ids) != 2 || !ids[ownerID] || !ids[otherID]) {
				t.Fatalf("priority IDs = %v", ids)
			}
			return err
		}))
	})
}
