package us.jcedeno.nexus.client.testing;

import static us.jcedeno.nexus.proto.v1.ServerPhase.*;
import static us.jcedeno.nexus.proto.v1.Visibility.*;

import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import us.jcedeno.nexus.client.ControlPlaneClient;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.*;

/** Stateful, seeded control plane for standalone lobby and proxy development. */
public final class FakeControlPlaneClient implements ControlPlaneClient {
    private final List<Template> templates = DevFixtures.templates();
    private final Map<String, Server> servers = new LinkedHashMap<>();
    private final Map<String, PlayerProfile> profiles = new HashMap<>();
    private final List<PlayerStats> stats = DevFixtures.stats();
    private final Map<String, Ticket> tickets = new LinkedHashMap<>();
    private final Map<String, Party> parties = new LinkedHashMap<>();
    private final Map<String, String> invites = new HashMap<>();
    private final Map<String, Object> boots = new HashMap<>();
    private final ScheduledExecutorService lifecycle = Executors.newSingleThreadScheduledExecutor(
        Thread.ofPlatform().daemon().name("nexus-dev-lifecycle").factory());
    private final FakeNexusEvents events;
    private boolean closed;

    /** Creates a seeded control plane for callers that do not consume lifecycle events. */
    public FakeControlPlaneClient() {
        this(null);
    }

    /** Pairs the control plane with a fake event bus owned by the caller. */
    public FakeControlPlaneClient(FakeNexusEvents events) {
        this.events = events;
        DevFixtures.servers().forEach(server -> servers.put(server.getId(), server));
    }

    @Override
    public CompletableFuture<Server> createServer(CreateServerRequest request) {
        return call(() -> {
            Template template = templates.stream().filter(value -> value.getId().equals(request.getTemplateId()))
                .findFirst().orElseThrow(() -> error("not_found", "Unknown template"));
            String name = request.getDisplayName().strip();
            String slug = request.getSlug().strip().toLowerCase(Locale.ROOT);
            if (name.isEmpty()) throw error("invalid_argument", "Display name is required");
            if (slug.isEmpty()) slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
            if (!slug.matches("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")) {
                throw error("invalid_argument", "Slug must be a DNS label");
            }
            String host = slug + DevFixtures.PLAY_DOMAIN;
            if (servers.values().stream().anyMatch(server -> server.getHostnamesList().contains(host))) {
                throw error("already_exists", "Slug is already in use");
            }
            Server.Builder server = Server.newBuilder().setId("srv-" + UUID.randomUUID().toString().substring(0, 8))
                .setSlug(slug).setDisplayName(name).setDescription(request.getDescription()).setKind(template.getKind())
                .setGameType(template.getGameType()).setTemplateId(template.getId()).setOwnerUuid(request.getActorUuid())
                .setVisibility(request.getVisibility() == VISIBILITY_UNSPECIFIED ? VISIBILITY_PUBLIC : request.getVisibility())
                .setRegion(request.getRegion().isBlank() ? "dev" : request.getRegion())
                .setResources(template.getDefaultResources()).setMaxPlayers(template.getDefaultMaxPlayers())
                .setPhase(SERVER_PHASE_STARTING).addHostnames(host).setCreatedAt(DevFixtures.now());
            template.getOptionsList().forEach(option -> server.putSettings(option.getKey(), option.getDefaultValue()));
            Server created = change(server.putAllSettings(request.getSettingsMap()).build(), "created");
            finishBoot(created.getId(), 25565);
            return created;
        });
    }

    @Override
    public CompletableFuture<Server> getServer(String id) {
        return call(() -> server(id));
    }

    @Override
    public CompletableFuture<ListServersResponse> listServers(ListServersRequest request) {
        return call(() -> {
            String search = request.getSearch().strip().toLowerCase(Locale.ROOT);
            Comparator<Server> order = switch (request.getOrderBy()) {
                case "name_asc" -> Comparator.comparing(Server::getDisplayName, String.CASE_INSENSITIVE_ORDER);
                case "created_desc" -> Comparator.<Server>comparingLong(server -> server.getCreatedAt().getSeconds())
                    .thenComparingInt(server -> server.getCreatedAt().getNanos()).reversed();
                default -> Comparator.comparingInt(Server::getOnlinePlayers).reversed();
            };
            List<Server> matches = servers.values().stream()
                .filter(server -> request.getKindsCount() == 0 || request.getKindsList().contains(server.getKind()))
                .filter(server -> request.getGameTypesCount() == 0 || request.getGameTypesList().contains(server.getGameType()))
                .filter(server -> request.getPhasesCount() == 0 || request.getPhasesList().contains(server.getPhase()))
                .filter(server -> request.getOwnerUuid().isEmpty() || request.getOwnerUuid().equals(server.getOwnerUuid()))
                .filter(server -> request.getViewerUuid().isEmpty() || server.getVisibility() == VISIBILITY_PUBLIC
                    || member(server, request.getViewerUuid()))
                .filter(server -> !request.getPublicOnly() || server.getVisibility() == VISIBILITY_PUBLIC)
                .filter(server -> (server.getDisplayName() + " " + server.getSlug() + " " + server.getDescription())
                    .toLowerCase(Locale.ROOT).contains(search))
                .sorted(order.thenComparing(Server::getId)).toList();
            int pageSize = request.getPage().getPageSize() > 0 ? Math.min(100, request.getPage().getPageSize()) : 25;
            int start;
            try {
                String token = request.getPage().getPageToken();
                start = token.isEmpty() ? 0 : Integer.parseInt(token);
            } catch (NumberFormatException e) {
                throw error("invalid_argument", "Invalid page token");
            }
            if (start < 0 || start > matches.size()) throw error("invalid_argument", "Invalid page token");
            int end = Math.min(start + pageSize, matches.size());
            return ListServersResponse.newBuilder().addAllServers(matches.subList(start, end))
                .setNextPageToken(end == matches.size() ? "" : Integer.toString(end)).build();
        });
    }

    @Override
    public CompletableFuture<Server> updateServer(UpdateServerRequest request) {
        return call(() -> {
            Server server = ownedServer(request.getId(), request.getActorUuid());
            Server.Builder edit = server.toBuilder();
            if (request.hasDisplayName()) edit.setDisplayName(request.getDisplayName());
            if (request.hasDescription()) edit.setDescription(request.getDescription());
            if (request.hasVisibility()) edit.setVisibility(request.getVisibility());
            if (request.hasMotd()) edit.setMotd(request.getMotd());
            request.getSettingsMap().forEach((key, value) -> {
                if (value.isEmpty()) edit.removeSettings(key);
                else edit.putSettings(key, value);
            });
            var members = new LinkedHashSet<>(server.getMemberUuidsList());
            members.addAll(request.getAddMemberUuidsList());
            members.removeAll(request.getRemoveMemberUuidsList());
            return change(edit.clearMemberUuids().addAllMemberUuids(members).build(), "updated");
        });
    }

    @Override
    public CompletableFuture<Server> startServer(StartServerRequest request) {
        return call(() -> start(ownedServer(request.getId(), request.getActorUuid())));
    }

    @Override
    public CompletableFuture<Server> stopServer(StopServerRequest request) {
        return call(() -> {
            Server server = ownedServer(request.getId(), request.getActorUuid());
            ServerPhase phase = server.getKind() == ServerKind.SERVER_KIND_PERSISTENT ? SERVER_PHASE_HIBERNATED : SERVER_PHASE_TERMINATED;
            cancelBoot(server.getId());
            return change(server.toBuilder().setPhase(phase).clearAddress().setOnlinePlayers(0).build(), "phase_changed");
        });
    }

    @Override
    public CompletableFuture<Void> deleteServer(DeleteServerRequest request) {
        return call(() -> {
            Server server = ownedServer(request.getId(), request.getActorUuid());
            servers.remove(server.getId());
            cancelBoot(server.getId());
            emit(server.toBuilder().setPhase(SERVER_PHASE_TERMINATED).clearAddress().setOnlinePlayers(0).build(),
                server.getPhase(), "deleted");
            return null;
        });
    }

    @Override
    public CompletableFuture<ResolveHostResponse> resolveHost(ResolveHostRequest request) {
        return call(() -> {
            String host = request.getHostname().toLowerCase(Locale.ROOT).replaceFirst("\\.$", "");
            Server server = servers.values().stream().filter(value -> value.getHostnamesList().contains(host)).findFirst().orElse(null);
            if (server == null) return ResolveHostResponse.getDefaultInstance();
            boolean privateServer = server.getVisibility() == VISIBILITY_PRIVATE;
            if (request.getIsLogin() && privateServer && !member(server, request.getPlayerUuid())) {
                return ResolveHostResponse.newBuilder().setDenyReason("<red>This server is private.</red>").build();
            }
            boolean wake = request.getIsLogin() || (request.getIsPing() && !privateServer
                && Boolean.parseBoolean(server.getSettingsOrDefault("wakeOnPing", "false")));
            if (wake && server.getPhase() == SERVER_PHASE_HIBERNATED) server = start(server);
            boolean waking = server.getPhase() == SERVER_PHASE_STARTING;
            return ResolveHostResponse.newBuilder().setServer(server).setWaking(waking).setEstimatedReadySeconds(waking ? 2 : 0).build();
        });
    }

    @Override
    public CompletableFuture<AddCustomDomainResponse> addCustomDomain(AddCustomDomainRequest request) {
        return call(() -> {
            Server server = ownedServer(request.getId(), request.getActorUuid());
            if (request.getHostname().isBlank()) throw error("invalid_argument", "Hostname is required");
            return AddCustomDomainResponse.newBuilder().setCnameTarget(server.getHostnames(0))
                .setVerificationToken(UUID.randomUUID().toString()).build();
        });
    }

    @Override
    public CompletableFuture<ListTemplatesResponse> listTemplates(ListTemplatesRequest request) {
        return call(() -> ListTemplatesResponse.newBuilder().addAllTemplates(templates.stream()
            .filter(template -> !request.getPlayerCreatableOnly() || template.getPlayerCreatable()).toList()).build());
    }

    @Override
    public CompletableFuture<EnqueueResponse> enqueue(EnqueueRequest request) {
        return call(() -> {
            if (request.getGameType().isBlank() || request.getPlayersCount() == 0
                || request.getPlayersList().stream().anyMatch(player -> player.getUuid().isBlank())) {
                throw error("invalid_argument", "Game type and players are required");
            }
            if (request.getPlayersList().stream().anyMatch(player -> ticket(player.getUuid()) != null)) {
                throw error("already_exists", "A player is already queued");
            }
            Ticket ticket = new Ticket(UUID.randomUUID().toString(), request.getGameType(), request.getMode(), request.getPlayersList());
            tickets.put(ticket.id(), ticket);
            return EnqueueResponse.newBuilder().setTicketId(ticket.id()).setPosition(position(ticket)).setEstimatedWaitSeconds(15).build();
        });
    }

    @Override
    public CompletableFuture<Void> dequeue(String playerUuid) {
        return call(() -> {
            Ticket ticket = ticket(playerUuid);
            if (ticket != null) tickets.remove(ticket.id());
            return null;
        });
    }

    @Override
    public CompletableFuture<GetQueuesResponse> getQueues() {
        return call(() -> {
            Map<List<String>, QueueStatus> queues = new LinkedHashMap<>();
            DevFixtures.queues().forEach(queue -> queues.put(List.of(queue.getGameType(), queue.getMode()), queue));
            tickets.values().forEach(ticket -> queues.compute(List.of(ticket.game(), ticket.mode()), (key, value) -> {
                var queue = value == null ? QueueStatus.newBuilder().setGameType(ticket.game()).setMode(ticket.mode()) : value.toBuilder();
                return queue.setPlayersQueued(queue.getPlayersQueued() + ticket.players().size()).build();
            }));
            return GetQueuesResponse.newBuilder().addAllQueues(queues.values()).build();
        });
    }

    @Override
    public CompletableFuture<GetTicketResponse> getTicket(String playerUuid) {
        return call(() -> {
            Ticket ticket = ticket(playerUuid);
            return ticket == null ? GetTicketResponse.getDefaultInstance() : GetTicketResponse.newBuilder()
                .setTicketId(ticket.id()).setGameType(ticket.game()).setMode(ticket.mode()).setPosition(position(ticket)).build();
        });
    }

    @Override
    public CompletableFuture<PlayerProfile> getProfile(String uuid) {
        return call(() -> profile(uuid).toBuilder()
            .setOwnedServers((int) servers.values().stream().filter(server -> server.getOwnerUuid().equals(uuid)).count()).build());
    }

    @Override
    public CompletableFuture<PlayerProfile> touchProfile(TouchProfileRequest request) {
        return call(() -> {
            String uuid = request.getPlayer().getUuid();
            PlayerProfile profile = profile(uuid).toBuilder().setName(request.getPlayer().getName())
                .setLocale(request.getLocale().isBlank() ? "en_US" : request.getLocale()).setLastSeen(DevFixtures.now()).build();
            profiles.put(uuid, profile);
            return profile;
        });
    }

    @Override
    public CompletableFuture<PlayerStats> getStats(String uuid, String gameType) {
        return call(() -> stats.stream().filter(row -> row.getUuid().equals(uuid) && row.getGameType().equals(gameType))
            .findFirst().orElseGet(() -> PlayerStats.newBuilder().setUuid(uuid).setGameType(gameType).build()));
    }

    @Override
    public CompletableFuture<LeaderboardResponse> leaderboard(LeaderboardRequest request) {
        return call(() -> {
            List<LeaderboardEntry> values = stats.stream().filter(row -> row.getGameType().equals(request.getGameType()))
                .flatMap(row -> row.getStatsList().stream().filter(stat -> stat.getKey().equals(request.getStatKey()))
                    .map(stat -> LeaderboardEntry.newBuilder().setValue(stat.getValue()).setPlayer(PlayerRef.newBuilder()
                        .setUuid(row.getUuid()).setName(profile(row.getUuid()).getName())).build()))
                .sorted(Comparator.comparingLong(LeaderboardEntry::getValue).reversed()).toList();
            var result = LeaderboardResponse.newBuilder();
            int limit = request.getLimit() <= 0 ? 10 : request.getLimit();
            for (int index = 0; index < Math.min(limit, values.size()); index++) {
                result.addEntries(values.get(index).toBuilder().setRank(index + 1));
            }
            return result.build();
        });
    }

    @Override
    public CompletableFuture<Party> getParty(String playerUuid) {
        return call(() -> {
            Party party = party(playerUuid);
            return party == null ? Party.getDefaultInstance() : party;
        });
    }

    @Override
    public CompletableFuture<Party> inviteToParty(InviteToPartyRequest request) {
        return call(() -> {
            String leader = request.getLeaderUuid();
            Party party = party(leader);
            if (party == null) {
                PlayerRef ref = PlayerRef.newBuilder().setUuid(leader).setName(profile(leader).getName()).build();
                party = Party.newBuilder().setId(UUID.randomUUID().toString()).setLeader(ref).addMembers(ref).build();
                parties.put(party.getId(), party);
            }
            if (!party.getLeader().getUuid().equals(leader)) throw error("permission_denied", "Only the leader can invite players");
            invites.put(request.getInvitee().getUuid(), party.getId());
            emitParty(party, "invite", request.getInvitee());
            return party;
        });
    }

    @Override
    public CompletableFuture<Party> acceptPartyInvite(AcceptPartyInviteRequest request) {
        return call(() -> {
            String uuid = request.getPlayerUuid();
            Party party = parties.get(request.getPartyId());
            if (party == null || !party.getId().equals(invites.get(uuid))) throw error("not_found", "No active party invite");
            if (party(uuid) != null) throw error("already_exists", "Player already has a party");
            invites.remove(uuid);
            PlayerRef player = PlayerRef.newBuilder().setUuid(uuid).setName(profile(uuid).getName()).build();
            Party updated = party.toBuilder().addMembers(player).build();
            parties.put(party.getId(), updated);
            emitParty(updated, "join", player);
            return updated;
        });
    }

    @Override
    public CompletableFuture<Void> leaveParty(String playerUuid) {
        return call(() -> {
            Party party = party(playerUuid);
            if (party == null) return null;
            PlayerRef player = party.getMembersList().stream().filter(ref -> ref.getUuid().equals(playerUuid)).findFirst().orElseThrow();
            if (party.getLeader().equals(player)) {
                parties.remove(party.getId());
                invites.values().removeIf(party.getId()::equals);
                emitParty(party, "disband", player);
            } else {
                Party updated = party.toBuilder().clearMembers().addAllMembers(party.getMembersList().stream()
                    .filter(ref -> !ref.getUuid().equals(playerUuid)).toList()).build();
                parties.put(party.getId(), updated);
                emitParty(updated, "leave", player);
            }
            return null;
        });
    }

    @Override
    public CompletableFuture<GetPlayerRolesResponse> getPlayerRoles(java.util.Collection<String> uuids) {
        return call(() -> {
            var response = GetPlayerRolesResponse.newBuilder();
            new LinkedHashSet<>(uuids).forEach(uuid -> response.addPlayers(PlayerRoles.newBuilder().setUuid(uuid)
                .addAllRoles(profiles.containsKey(uuid) ? profiles.get(uuid).getRolesList() : List.of())));
            return response.build();
        });
    }

    /** Replaces a player's network roles, as SetPlayerRoles would, for development fixtures and tests. */
    public CompletableFuture<PlayerProfile> setRoles(String uuid, List<String> roles) {
        return call(() -> {
            PlayerProfile updated = profile(uuid).toBuilder().clearRoles().addAllRoles(roles).build();
            profiles.put(uuid, updated);
            return updated;
        });
    }

    @Override
    public synchronized void close() {
        closed = true;
        lifecycle.shutdownNow();
        boots.clear();
    }

    private <T> CompletableFuture<T> call(Supplier<T> action) {
        synchronized (this) {
            try {
                if (closed) throw error("unavailable", "Fake control plane is closed");
                return CompletableFuture.completedFuture(action.get());
            } catch (RuntimeException e) {
                return CompletableFuture.failedFuture(e);
            }
        }
    }

    private Server start(Server server) {
        if (server.getPhase() == SERVER_PHASE_READY) return server;
        if (!boots.containsKey(server.getId())) {
            server = change(server.toBuilder().setPhase(SERVER_PHASE_STARTING).clearAddress().build(), "phase_changed");
            finishBoot(server.getId(), server.getId().equals("mossy-hollow") ? 25567 : 25565);
        }
        return server;
    }

    private void finishBoot(String id, int port) {
        Object generation = new Object();
        boots.put(id, generation);
        lifecycle.schedule(() -> {
            synchronized (this) {
                if (closed || boots.get(id) != generation) return;
                boots.remove(id);
                Server server = servers.get(id);
                change(server.toBuilder().setPhase(SERVER_PHASE_READY)
                    .setAddress(Address.newBuilder().setHost("127.0.0.1").setPort(port)).build(), "phase_changed");
            }
        }, 2, TimeUnit.SECONDS);
    }

    private void cancelBoot(String id) {
        boots.remove(id);
    }

    private Server change(Server server, String type) {
        Server previous = servers.put(server.getId(), server);
        emit(server, previous == null ? SERVER_PHASE_UNSPECIFIED : previous.getPhase(), type);
        return server;
    }

    private void emit(Server server, ServerPhase previous, String type) {
        if (events == null) return;
        DevFixtures.heartbeat(server).ifPresentOrElse(events::putServerStatus, () -> events.removeServerStatus(server.getId()));
        events.publish(FakeNexusEvents.SUBJECT_SERVER_LIFECYCLE, ServerLifecycleEvent.newBuilder()
            .setServer(server).setPreviousPhase(previous).setChange(type).setAt(DevFixtures.now()).build());
    }

    private void emitParty(Party party, String type, PlayerRef player) {
        if (events == null) return;
        events.publish(FakeNexusEvents.SUBJECT_PARTY_PREFIX + party.getId(), PartyEvent.newBuilder()
            .setPartyId(party.getId()).setType(type).setActor(player)
            .addAllMemberUuids(party.getMembersList().stream().map(PlayerRef::getUuid).toList()).build());
    }

    private Server server(String id) {
        Server server = servers.get(id);
        if (server == null) throw error("not_found", "Unknown server " + id);
        return server;
    }

    private Server ownedServer(String id, String actor) {
        Server server = server(id);
        if (!actor.isEmpty() && !actor.equals(server.getOwnerUuid())) throw error("permission_denied", "Server owner required");
        return server;
    }

    private static boolean member(Server server, String uuid) {
        return !uuid.isEmpty() && (uuid.equals(server.getOwnerUuid()) || server.getMemberUuidsList().contains(uuid));
    }

    private Ticket ticket(String uuid) {
        return tickets.values().stream().filter(ticket -> ticket.players().stream().anyMatch(ref -> ref.getUuid().equals(uuid)))
            .findFirst().orElse(null);
    }

    private int position(Ticket ticket) {
        return 1 + (int) tickets.values().stream().takeWhile(value -> value != ticket)
            .filter(value -> value.game().equals(ticket.game()) && value.mode().equals(ticket.mode())).count();
    }

    private PlayerProfile profile(String uuid) {
        return profiles.computeIfAbsent(uuid, key -> PlayerProfile.newBuilder().setUuid(uuid).setPlan("free")
            .setName(DevFixtures.profileName(uuid)).setLocale("en_US").setFirstSeen(DevFixtures.now()).setLastSeen(DevFixtures.now()).setMaxOwnedServers(3).build());
    }

    private Party party(String uuid) {
        return parties.values().stream().filter(value -> value.getMembersList().stream().anyMatch(ref -> ref.getUuid().equals(uuid)))
            .findFirst().orElse(null);
    }

    private static NexusRpcException error(String code, String message) {
        return new NexusRpcException(code, message);
    }

    private record Ticket(String id, String game, String mode, List<PlayerRef> players) {}
}
