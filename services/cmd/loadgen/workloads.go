package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"slices"
	"strings"
	"sync"
	"time"

	"connectrpc.com/connect"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform/matchresult"
	"github.com/google/uuid"
	"google.golang.org/protobuf/types/known/timestamppb"
)

type queue struct{ game, mode string }

var queues = [...]queue{{"duels", "casual"}, {"duels", "ranked"}, {"bedwars", "fours"}}

func (q queue) fleet() string { return q.game + "-" + q.mode }
func serverID(i int) string   { return fmt.Sprintf("load-%04d", i) }

func (f *fixture) writeCatalog(work string) (string, error) {
	dir := filepath.Join(work, "catalog")
	if err := os.Mkdir(dir, 0o700); err != nil {
		return "", err
	}
	chart, err := os.ReadFile(f.chart)
	if err != nil {
		return "", err
	}
	if err := os.WriteFile(filepath.Join(dir, "chart.yaml"), chart, 0o600); err != nil {
		return "", err
	}
	var catalog strings.Builder
	for i := range f.servers {
		q := queues[i%len(queues)]
		fmt.Fprintf(&catalog, `---
apiVersion: nexus.jcedeno.us/v1alpha1
kind: MinecraftServer
metadata: {name: %s}
spec:
  serverID: %s
  kind: Minigame
  gameType: %s
  templateRef: %s
  fleet: %s
  maxPlayers: 100
  displayName: "Load server %04d"
  settings: {game.mode: %s}
status: {phase: Ready, podIP: 127.0.0.1, port: 25565, players: %d, gameState: WAITING}
`, serverID(i), serverID(i), q.game, q.game, q.fleet(), i, q.mode, i%29)
	}
	return dir, os.WriteFile(filepath.Join(dir, "servers.yaml"), []byte(catalog.String()), 0o600)
}

func (f *fixture) heartbeat(ctx context.Context, i int, players []*v1.PlayerRef, capacity int) error {
	q := queues[i%len(queues)]
	return put(ctx, f.heartbeats, serverID(i), &v1.ServerHeartbeatEvent{
		ServerId: serverID(i), GameType: q.game, Fleet: q.fleet(), Region: "load",
		Kind: v1.ServerKind_SERVER_KIND_MINIGAME, Address: &v1.Address{Host: "127.0.0.1", Port: 25565},
		At: timestamppb.Now(), Heartbeat: &v1.InstanceHeartbeat{GameState: v1.GameState_GAME_STATE_WAITING,
			Players: players, OpenSlots: int32(capacity - len(players)), MaxPlayers: int32(capacity), Tps: 20, Mspt: 8},
	})
}

func (f *fixture) location(ctx context.Context, p *v1.PlayerRef, server string) error {
	now := timestamppb.Now()
	return put(ctx, f.presence, p.Uuid, &v1.PlayerLocation{Player: p, ProxyId: "load", ServerId: server,
		At: now, SessionStartedAt: now, SessionId: p.Uuid})
}

func (f *fixture) list(ctx context.Context, token, order string) (*v1.ListServersResponse, error) {
	r, err := f.serverAPI.ListServers(ctx, request(&v1.ListServersRequest{PublicOnly: true, OrderBy: order,
		Page: &v1.PageRequest{PageSize: 50, PageToken: token}}, f.admin))
	if err != nil {
		return nil, err
	}
	if len(r.Msg.Servers) == 0 {
		return nil, errors.New("directory returned an empty page")
	}
	return r.Msg, nil
}

func (f *fixture) infrastructure(ctx context.Context, output *json.Encoder) error {
	// Check pagination independently before replaying cached cursor tokens under load.
	var cursors []string
	seen := make(map[string]bool)
	for token := ""; ; {
		page, err := f.list(ctx, token, "players_desc")
		if err != nil {
			return err
		}
		for _, entry := range page.Servers {
			if seen[entry.Id] {
				return fmt.Errorf("directory repeated server %s", entry.Id)
			}
			seen[entry.Id] = true
		}
		token = page.NextPageToken
		if token == "" {
			break
		}
		cursors = append(cursors, token)
	}
	if len(seen) != f.servers {
		return fmt.Errorf("directory showed %d distinct servers, expected %d", len(seen), f.servers)
	}
	if err := f.measure(ctx, output, "directory.first_page", f.operations, 0, func(_ int) error {
		_, err := f.list(ctx, "", "players_desc")
		return err
	}); err != nil {
		return err
	}
	if len(cursors) != 0 {
		if err := f.measure(ctx, output, "directory.later_pages", f.operations, 0, func(i int) error {
			_, err := f.list(ctx, cursors[i%len(cursors)], "players_desc")
			return err
		}); err != nil {
			return err
		}
	}
	for range 3 {
		if err := f.measure(ctx, output, "heartbeats.broker_ack", min(f.servers, 500), 0, func(i int) error {
			return f.heartbeat(ctx, i, nil, 32)
		}); err != nil {
			return err
		}
	}
	observed, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	if err := poll(observed, 25*time.Millisecond, func() (bool, error) {
		view, err := f.queueAPI.GetQueues(observed, request(&v1.GetQueuesRequest{}, f.proxy))
		if err != nil {
			return false, err
		}
		var open int
		for _, queue := range view.Msg.Queues {
			open += int(queue.OpenServers)
		}
		return open == min(f.servers, 500), nil
	}); err != nil {
		return fmt.Errorf("wait for control plane to observe the heartbeat burst: %w", err)
	}
	if err := f.measure(ctx, output, "heartbeats.queue_view", f.operations, 0, func(_ int) error {
		_, err := f.queueAPI.GetQueues(ctx, request(&v1.GetQueuesRequest{}, f.proxy))
		return err
	}); err != nil {
		return err
	}
	return f.measure(ctx, output, "presence.join_switch_leave", f.operations, 0, func(i int) error {
		p := ref(100000 + i)
		if err := f.location(ctx, p, serverID(0)); err != nil {
			return err
		}
		if err := f.location(ctx, p, serverID(1)); err != nil {
			return err
		}
		return f.presence.Delete(ctx, p.Uuid)
	})
}

func (f *fixture) results(ctx context.Context, output *json.Encoder) error {
	host := serverID(0)
	token, err := f.token("server", "server:"+host,
		uuid.NewSHA1(uuid.NameSpaceURL, []byte("nexus-static-catalog:MinecraftServer/load/"+host)).String(), 1)
	if err != nil {
		return err
	}
	players := make([]*v1.PlayerRef, f.operations*2)
	for i := range players {
		players[i] = ref(200000 + i)
	}
	for first := 0; first < len(players); first += 1000 {
		part := players[first:min(first+1000, len(players))]
		if err := f.measure(ctx, output, "results.seed_presence", len(part), 0, func(i int) error {
			return f.location(ctx, part[i], host)
		}); err != nil {
			return err
		}
	}
	client := connect.NewClient[v1.MatchResultEvent, v1.ReportMatchResultResponse](f.http, f.base+matchresult.Procedure)
	send := func(ctx context.Context, i int, start time.Time) error {
		pair := players[2*i : 2*i+2]
		_, err := client.CallUnary(ctx, request(&v1.MatchResultEvent{ServerId: host, At: timestamppb.New(start),
			Result: &v1.MatchResult{GameType: "duels", Mode: "casual", DurationSeconds: 120,
				ResultId: resultID(i), Participants: pair, Winners: pair[:1],
				Stats: map[string]*v1.StatDeltas{pair[0].Uuid: {Deltas: map[string]int64{"wins": 1, "games_played": 1}},
					pair[1].Uuid: {Deltas: map[string]int64{"games_played": 1}}}}}, token))
		return err
	}
	ready, cancel := context.WithTimeout(ctx, 12*time.Second)
	defer cancel()
	if err := poll(ready, 200*time.Millisecond, func() (bool, error) {
		err := send(ready, 0, time.Now())
		switch connect.CodeOf(err) {
		case connect.CodeUnauthenticated, connect.CodeFailedPrecondition, connect.CodeUnavailable:
			return false, nil
		default:
			return err == nil, err
		}
	}); err != nil {
		return fmt.Errorf("verified admission did not become ready: %w", err)
	}
	// The probe reuses the first event ID. Measure fresh IDs for all other events.
	started := make([]time.Time, f.operations)
	started[0] = time.Now()
	var stampMu sync.Mutex
	remaining := f.operations
	delays := make([]time.Duration, 0, f.operations)
	observed := make(map[string]bool, f.operations)
	ids := make(map[string]int, f.operations)
	for i := range f.operations {
		// This mirrors the public event key used by the durable progression store.
		key, _ := json.Marshal([]string{host, resultID(i)})
		hash := sha256.Sum256(key)
		ids[hex.EncodeToString(hash[:])] = i
	}
	observe, stop := context.WithCancel(ctx)
	defer stop()
	done := make(chan error, 1)
	began := time.Now()
	go func() {
		done <- poll(observe, 25*time.Millisecond, func() (bool, error) {
			rows, err := f.databasePool.Query(observe, "SELECT id FROM progression_documents WHERE kind='match' AND player=''")
			if err != nil {
				return false, err
			}
			defer rows.Close()
			now := time.Now()
			for rows.Next() {
				var id string
				if err := rows.Scan(&id); err != nil {
					return false, err
				}
				i, exists := ids[id]
				if exists && !observed[id] {
					stampMu.Lock()
					start := started[i]
					stampMu.Unlock()
					if !start.IsZero() {
						observed[id] = true
						delays = append(delays, now.Sub(start))
						remaining--
					}
				}
			}
			return remaining == 0, rows.Err()
		})
	}()
	if err := f.measure(ctx, output, "results.admission", f.operations-1, f.resultRate, func(i int) error {
		i++
		now := time.Now()
		stampMu.Lock()
		started[i] = now
		stampMu.Unlock()
		return send(ctx, i, now)
	}); err != nil {
		return err
	}
	select {
	case <-time.After(90 * time.Second):
		stop()
		<-done
	case err := <-done:
		if err != nil {
			return err
		}
	}
	var ingestError error
	if remaining != 0 {
		ingestError = fmt.Errorf("%d progression receipts are missing", remaining)
	}
	if err := reportMetric(output, "progression.ingestion_receipt", time.Since(began), delays, remaining, ingestError); err != nil {
		return err
	}
	return f.measure(ctx, output, "progression.leaderboard", f.operations, 0, func(_ int) error {
		board, err := f.progression.GetProgressionLeaderboard(ctx, request(&v1.GetProgressionLeaderboardRequest{
			GameType: "duels", StatKey: "wins", Metric: v1.ProgressionMetric_PROGRESSION_METRIC_STAT,
			Period: v1.ProgressionPeriod_PROGRESSION_PERIOD_ALL_TIME, Limit: 50,
		}, f.admin))
		if err == nil && len(board.Msg.Entries) == 0 {
			return errors.New("progression leaderboard is empty after ingestion")
		}
		return err
	})
}

func resultID(i int) string { return fmt.Sprintf("load-result-%08d", i) }

func (f *fixture) purchaseAndGift(ctx context.Context, output *json.Encoder) error {
	currency := v1.EconomyCurrency_ECONOMY_CURRENCY_COINS
	catalog, err := f.economy.ListCatalog(ctx, request(&v1.ListCatalogRequest{}, f.admin))
	if err != nil {
		return err
	}
	var products []*v1.EconomyProduct
	for _, product := range catalog.Msg.Products {
		if product.Kind == v1.EconomyProductKind_ECONOMY_PRODUCT_KIND_COSMETIC && product.Giftable &&
			product.GetPrice().GetCoins() > 0 && product.GetRequirements().GetSupporterRankId() == "" &&
			len(product.GetRequirements().GetOwnedItemIds()) == 0 {
			products = append(products, product)
		}
	}
	if len(products) == 0 {
		return errors.New("no giftable coin cosmetics in the load catalog")
	}
	const payerCount = 4
	var buyers [payerCount]*v1.PlayerRef
	var debited int64
	offer := products[0]
	balance := int64(f.operations)*offer.GetPrice().GetCoins() + 1000
	for _, product := range products {
		balance += product.GetPrice().GetCoins()
	}
	for i := range buyers {
		buyers[i] = ref(500000 + i)
		_, err := f.economy.AdjustEconomyBalance(ctx, request(&v1.AdjustEconomyBalanceRequest{
			PlayerUuid: buyers[i].Uuid, Currency: currency, Delta: balance, Reason: "load fixture",
			IdempotencyKey: fmt.Sprintf("fund-%d", i)}, f.admin))
		if err != nil {
			return err
		}
	}
	buy := func(i int) error {
		buyer, product := buyers[i%payerCount], products[i/payerCount]
		resp, err := f.economy.PurchaseProduct(ctx, request(&v1.PurchaseProductRequest{PlayerUuid: buyer.Uuid,
			ProductId: product.Id, Currency: currency, IdempotencyKey: fmt.Sprintf("buy-%d", i), ExpectedProduct: product}, f.admin))
		if err == nil && resp.Msg.GetPurchase().GetAmount() != product.GetPrice().GetCoins() {
			return errors.New("purchase receipt amount differs from the offer")
		}
		return err
	}
	buyCount := min(payerCount*len(products), f.operations)
	if err := f.measure(ctx, output, "economy.purchase_contended", buyCount, 0, buy); err != nil {
		return err
	}
	if err := f.measure(ctx, output, "economy.purchase_replay", f.operations, 0, func(i int) error {
		return buy(i % buyCount)
	}); err != nil {
		return err
	}
	if err := f.measure(ctx, output, "economy.gift_contended", f.operations, 0, func(i int) error {
		recipient := ref(600000 + i)
		// All transactions debit the same giver, with different gifts and recipients.
		resp, err := f.economy.GiftProduct(ctx, request(&v1.GiftProductRequest{
			PlayerUuid: buyers[0].Uuid, RecipientUuid: recipient.Uuid, ProductId: offer.Id, Currency: currency,
			IdempotencyKey: fmt.Sprintf("gift-%d", i), ExpectedProduct: offer}, f.admin))
		if err == nil && resp.Msg.GetPurchase().GetAmount() != offer.GetPrice().GetCoins() {
			return errors.New("gift receipt amount differs from the offer")
		}
		return err
	}); err != nil {
		return err
	}
	for i := 0; i < buyCount; i += payerCount {
		debited += products[i/payerCount].GetPrice().GetCoins()
	}
	debited += int64(f.operations) * offer.GetPrice().GetCoins()
	wallet, err := f.economy.GetWallet(ctx, request(&v1.GetWalletRequest{PlayerUuid: buyers[0].Uuid}, f.admin))
	if err != nil {
		return err
	}
	if wallet.Msg.GetWallet().GetCoins() != balance-debited {
		return fmt.Errorf("hot wallet has %d coins, expected %d", wallet.Msg.GetWallet().GetCoins(), balance-debited)
	}
	return nil
}

func sameRoster(expected, actual []*v1.PlayerRef) bool {
	return slices.EqualFunc(expected, actual, func(a, b *v1.PlayerRef) bool { return a.GetUuid() == b.GetUuid() })
}
