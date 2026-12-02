package controlplane

import (
	"cmp"
	"context"
	"crypto/ed25519"
	"maps"
	"slices"
	"strconv"
	"strings"
	"time"

	"connectrpc.com/connect"
	api "github.com/HynixCorp/nexus/services/api/v1alpha1"
	v1 "github.com/HynixCorp/nexus/services/gen/nexus/v1"
	"github.com/HynixCorp/nexus/services/internal/platform"
	"google.golang.org/protobuf/types/known/timestamppb"
)

const tournamentArenaSetting = "tournament.arena"

// DefaultTournamentArenaLimit bounds private arenas sharing the cluster.
const DefaultTournamentArenaLimit = 16

const seasonalOnlyAnnotation = "nexus.jcedeno.us/seasonal-mode-only"

// ConfigureTournamentArenas sets the cluster-wide arena budget and installs the
// durable recipient of verified arena results.
func (s *Service) ConfigureTournamentArenas(limit int, admit func(context.Context, *v1.MatchResultEvent) error) {
	s.tournamentArenaLimit, s.admitArenaResult = limit, admit
}

// PublishTournamentMatch delivers an eligible arena result from its committed
// tournament outbox to the shared verified stream.
func (s *Service) PublishTournamentMatch(ctx context.Context, event *v1.MatchResultEvent) error {
	bus, ok := s.bus.(matchIntakeBus)
	if !ok || s.credentials == nil || len(s.credentials.key) != ed25519.PrivateKeySize {
		return rpcError(connect.CodeUnavailable, "verified match publishing is unavailable")
	}
	return bus.publishVerifiedMatch(ctx, s.credentials.key, event)
}

// EnsureTournamentArena stages a private, single-game allocation outside public
// fleet discovery. Repeated calls use the same desired operation and roster.
func (s *Service) EnsureTournamentArena(ctx context.Context, id, game, mode string, sides [2][]*v1.PlayerRef, featured bool) (bool, error) {
	template, err := s.template(ctx, game)
	if err != nil {
		return false, err
	}
	if template.Spec.Kind != api.KindMinigame || template.Spec.GameType != game || !template.DeletionTimestamp.IsZero() ||
		(template.Annotations[matchRewardsAnnotation] != "" && template.Annotations[matchRewardsAnnotation] != "enabled") {
		return false, rpcError(connect.CodeFailedPrecondition, "the tournament requires a verified minigame template")
	}
	settings := make(map[string]string)
	maps.Copy(settings, template.Spec.DefaultSettings)
	settings[tournamentArenaSetting] = id
	settings["game.mode"] = mode
	runtimeSize := len(sides[0]) + len(sides[1])
	settings["game.max-players"] = strconv.Itoa(runtimeSize)
	settings["game.min-players"] = strconv.Itoa(runtimeSize)
	settings["teams.size"] = strconv.Itoa(len(sides[0]))
	for i, side := range sides {
		var team []string
		for _, p := range side {
			team = append(team, p.Uuid)
		}
		settings[[]string{"tournament.first", "tournament.second"}[i]] = strings.Join(team, ",")
	}
	switch game {
	case "duels":
		settings["duels.arenas"] = "1"
	case "uhc":
		settings["uhc.min-players"] = strconv.Itoa(runtimeSize)
		settings["uhc.auto-start"] = "true"
	case "skywars":
		keyMode := "solo"
		if len(sides[0]) == 2 {
			keyMode = "doubles"
		}
		settings["skywars.min-players."+keyMode] = strconv.Itoa(runtimeSize)
	}
	// The participant capacity stays exact. Featured arenas have separate
	// transport capacity for a bounded number of read-only spectators.
	capacity := runtimeSize
	if featured {
		settings["tournament.featured"] = "true"
		capacity += 12
	}
	isReady := false
	created := false
	err = s.store.Write(ctx, func(tx transaction) error {
		record, found, err := get[serverRecord](tx, servers, id)
		if err != nil {
			return err
		}
		if found {
			if record.Deleting || record.Server.Settings[tournamentArenaSetting] != id {
				return rpcError(connect.CodeFailedPrecondition, "the tournament arena is unavailable")
			}
			isReady = record.Server.Phase == v1.ServerPhase_SERVER_PHASE_READY
			return nil
		}
		// Count staged, live, and deleting arenas until retirement is confirmed.
		// The same metadata write lock serializes this check and allocation.
		count, err := countTournamentArenas(tx)
		if err != nil {
			return err
		}
		if count >= cmp.Or(s.tournamentArenaLimit, DefaultTournamentArenaLimit) {
			return rpcError(connect.CodeResourceExhausted, "the tournament arena budget is full")
		}
		created = true
		lifecycle := template.Spec.Lifecycle
		lifecycle.DesiredState, lifecycle.WakeOnPing = api.DesiredRunning, false
		t := templateMessage(template)
		server := &v1.Server{
			Id: id, Slug: id, DisplayName: t.DisplayName + " Tournament", TemplateId: template.Name, GameType: game,
			Kind: t.Kind, Visibility: v1.Visibility_VISIBILITY_PRIVATE, Phase: pending, Settings: settings,
			Resources: t.DefaultResources, MaxPlayers: int32(capacity), Region: template.Spec.Placement.Region,
			CreatedAt: timestamppb.New(s.now()),
		}
		if err := saveServer(tx, serverRecord{Server: server, Managed: true, WakeRequestedAt: s.now()}); err != nil {
			return err
		}
		for _, side := range sides {
			for _, p := range side {
				if err := put(tx, serverMembers, memberKey(id, p.Uuid), id, p.Uuid); err != nil {
					return err
				}
			}
		}
		instance := &api.MinecraftServerSpec{
			ServerID: id, TemplateRef: template.Name, Kind: api.KindMinigame, GameType: game,
			DisplayName: server.DisplayName, MemoryMB: t.DefaultResources.MemoryMb, MaxPlayers: server.MaxPlayers,
			Settings: settings, Lifecycle: lifecycle, Persistence: api.PersistenceSpec{Mode: api.PersistenceEphemeral},
			Placement: api.PlacementSpec{Region: server.Region},
		}
		if err := stageOperation(tx, id, func(op *serverOperation) { op.Create = instance }); err != nil {
			return err
		}
		return s.queueLifecycle(tx, server, v1.ServerPhase_SERVER_PHASE_UNSPECIFIED, "created")
	})
	if err != nil {
		return false, err
	}
	if created {
		s.tryApply(ctx, id)
	}
	if !isReady {
		return false, nil
	}
	servers, err := s.liveServers(ctx)
	if err != nil {
		return false, err
	}
	return slices.ContainsFunc(servers, func(live LiveServer) bool {
		return live.Event.GetServerId() == id && joinable(live)
	}), nil
}

func countTournamentArenas(tx transaction) (int, error) {
	if pg, ok := tx.(postgresTx); ok {
		var count int
		err := pg.tx.QueryRow(pg.ctx, `SELECT count(*) FROM servers WHERE left(id, 4) = 'cup-'
   AND document#>>'{server,settings,tournament.arena}' = id AND document->>'retired' IS DISTINCT FROM 'true'`).Scan(&count)
		return count, err
	}
	records, err := scan[serverRecord](tx, servers, "")
	count := 0
	for _, record := range records {
		if strings.HasPrefix(record.id, "cup-") && record.value.Server.GetSettings()[tournamentArenaSetting] == record.id && !record.value.Retired {
			count++
		}
	}
	return count, err
}

// AdmitTournamentSpectator grants access only to an explicitly featured arena.
func (s *Service) AdmitTournamentSpectator(ctx context.Context, id, player string) error {
	return s.store.Write(ctx, func(tx transaction) error {
		r, err := readServer(tx, id)
		if err != nil {
			return err
		}
		if r.Server.Settings[tournamentArenaSetting] != id || r.Server.Settings["tournament.featured"] != "true" {
			return rpcError(connect.CodePermissionDenied, "the arena is private")
		}
		member := memberKey(id, player)
		if _, found, err := get[string](tx, serverMembers, member); err != nil || found {
			return err
		}
		members, err := scan[string](tx, serverMembers, id)
		if err != nil {
			return err
		}
		if len(members) >= int(r.Server.MaxPlayers) {
			return rpcError(connect.CodeResourceExhausted, "the spectator seats are full")
		}
		if err := put(tx, serverMembers, member, id, player); err != nil {
			return err
		}
		view, err := hydrateServer(tx, r)
		if err != nil {
			return err
		}
		return s.queueLifecycle(tx, view, r.Server.Phase, "updated")
	})
}

// RetireTournamentArena deletes the private allocation through normal retirement.
func (s *Service) RetireTournamentArena(ctx context.Context, id string) error {
	err := s.store.Read(ctx, func(tx transaction) error {
		record, err := readServer(tx, id)
		if err != nil {
			return err
		}
		if record.Server.Settings[tournamentArenaSetting] != id {
			return rpcError(connect.CodeFailedPrecondition, "not a tournament arena")
		}
		return nil
	})
	if err == nil {
		ctx = context.WithValue(ctx, identityKey{}, platform.Claims{Role: "admin"})
		retire, cancel := context.WithTimeout(ctx, 3*time.Second)
		defer cancel()
		_, err = s.DeleteServer(retire, connect.NewRequest(&v1.DeleteServerRequest{Id: id}))
	}
	if connect.CodeOf(err) == connect.CodeNotFound {
		return nil
	}
	return err
}

func matchesTournamentRoster(settings map[string]string, roster map[string]bool) bool {
	first := strings.Split(settings["tournament.first"], ",")
	second := strings.Split(settings["tournament.second"], ",")
	if len(first) != len(second) || len(roster) != len(first)+len(second) {
		return false
	}
	seen := make(map[string]bool, len(roster))
	for _, side := range [][]string{first, second} {
		for _, id := range side {
			if !roster[id] || seen[id] {
				return false
			}
			seen[id] = true
		}
	}
	return true
}

// UseSeasonalModes installs calendar gates for configured public matchmaking queues.
func (s *Service) UseSeasonalModes(read func(context.Context, time.Time) (map[string]bool, error)) {
	s.seasonalModes = read
}

func (s *Service) seasonalModeWindows(ctx context.Context, at time.Time) (map[string]bool, error) {
	if s.seasonalModes == nil {
		return nil, nil
	}
	windows, err := s.seasonalModes(ctx, at)
	if err != nil || len(windows) == 0 {
		return windows, err
	}
	fleets, err := s.queues(ctx)
	if err != nil {
		return nil, err
	}
	allowed := make(map[string]bool)
	for _, fleet := range fleets {
		key := fleet.key.game + "/" + fleet.key.mode
		if open, limited := windows[key]; limited && fleet.fleet.Annotations[seasonalOnlyAnnotation] == "true" {
			allowed[key] = open
		}
	}
	if len(allowed) == len(fleets) && !slices.ContainsFunc(fleets, func(f fleetQueue) bool {
		return allowed[f.key.game+"/"+f.key.mode]
	}) {
		return nil, nil
	}
	return allowed, nil
}

func modeOpen(windows map[string]bool, key queueKey) bool {
	open, restricted := windows[key.game+"/"+key.mode]
	return !restricted || open
}
