package us.jcedeno.nexus.skywars;

import static us.jcedeno.nexus.skywars.SkyWarsText.number;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Coordinates the lobby, team cages, live match clock and result lifecycle on the server thread. */
final class SkyWarsMatch {
    private enum Stage {
        WAITING(GameState.GAME_STATE_WAITING),
        CAGES(GameState.GAME_STATE_STARTING),
        PLAYING(GameState.GAME_STATE_IN_GAME),
        FAILED(GameState.GAME_STATE_ENDING);

        final GameState state;

        Stage(GameState state) {
            this.state = state;
        }
    }

    final JavaPlugin plugin;
    final GameSession session;
    final NexusApi api;
    final SkyWarsSettings settings;
    final SkyWarsArena arena;
    final SkyWarsMenus menus;
    final Location lobby;

    private final boolean custom;
    private final boolean nativeTeams;
    private final Map<Integer, Team> cageTeams = new HashMap<>();
    private final QueuedParties queuedParties = new QueuedParties();
    private boolean assignmentChanged;
    private final Set<UUID> inside = new HashSet<>();
    private final Set<Integer> styledCages = new HashSet<>();
    private final Set<UUID> armed = new HashSet<>();
    private final Set<UUID> voidDeaths = new HashSet<>();

    private CageRoster roster;
    private boolean hostRequested;
    private long countdownEnd;
    private long displayedSecond = -1;
    private long risingSince = -1;

    SkyWarsMatch(JavaPlugin plugin, GameSession session, NexusApi api, SkyWarsSettings settings,
                 SkyWarsLoot loot, SkyWarsKits kits) {
        this.plugin = plugin;
        this.session = session;
        this.api = api;
        this.settings = settings;
        lobby = plugin.getServer().getWorlds().getFirst().getSpawnLocation();
        arena = new SkyWarsArena(plugin, settings, loot);
        menus = new SkyWarsMenus(api, kits, player -> pregame() && playingParticipant(player));
        custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        nativeTeams = session.teams().teamSize() == settings.mode().teamSize;
        session.teams().friendlyFire(false);
        api.status().metadata("loot-mode", settings.lootMode().name().toLowerCase(Locale.ROOT));
        api.status().metadata("map", "Procedural");
    }

    Phase waitingPhase() {
        return phase(Stage.WAITING);
    }

    boolean pregame() {
        return session.state() == GameState.GAME_STATE_WAITING || cages();
    }

    boolean cages() {
        return session.state() == GameState.GAME_STATE_STARTING;
    }

    boolean playing() {
        return session.state() == GameState.GAME_STATE_IN_GAME;
    }

    boolean playingParticipant(Player player) {
        return session.participant(player.getUniqueId()).filter(p -> p.state() == State.ALIVE).isPresent();
    }

    boolean fighter(Player player) {
        return playing() && arena.contains(player.getWorld()) && playingParticipant(player);
    }

    boolean teammates(Player attacker, Player victim) {
        return roster != null && roster.teammates(attacker.getUniqueId(), victim.getUniqueId());
    }

    boolean host(Player player) {
        return custom && (player.hasPermission("nexus.skywars.host") || api.context().ownerUuid()
            .filter(owner -> owner.equalsIgnoreCase(player.getUniqueId().toString())).isPresent());
    }

    int hostStart(Player player) {
        if (!host(player) || session.state() != GameState.GAME_STATE_WAITING || api.status().drainRequested()) {
            tell(player, "host.unavailable");
            return 0;
        }
        if (online().size() < settings.minimum()) {
            tell(player, "host.minimum", number("count", settings.minimum()));
            return 0;
        }
        hostRequested = true;
        tell(player, "host.requested");
        return 1;
    }

    int hostCancel(Player player) {
        if (!host(player) || !pregame() || !(hostRequested || cages())) {
            tell(player, "host.unavailable");
            return 0;
        }
        if (cages()) {
            stopCountdown();
        } else {
            hostRequested = false;
            broadcast("countdown-cancelled", null);
        }
        return 1;
    }

    private Phase phase(Stage stage) {
        return new Phase() {
            @Override public String id() { return stage.name().toLowerCase(Locale.ROOT); }
            @Override public GameState gameState() { return stage.state; }

            @Override
            public void onEnter() {
                switch (stage) {
                    case WAITING -> resetLobby();
                    case CAGES -> startCountdown();
                    case PLAYING -> release();
                    case FAILED -> session.recycle(Duration.ofSeconds(5));
                }
            }

            @Override
            public void onTick(long ticks) {
                switch (stage) {
                    case WAITING -> waitForPlayers();
                    case CAGES -> countdown(ticks);
                    case PLAYING -> play(ticks);
                    case FAILED -> { }
                }
            }
        };
    }

    void assigned(Arrival arrival) {
        if (settings.mode().teamSize > 1 && pregame() && queuedParties.arrive(arrival)) {
            assignmentChanged = true;
        }
    }

    private Set<UUID> online() {
        return session.alive().stream().filter(p -> p.state() == State.ALIVE && p.player().isPresent())
            .map(Participant::uuid).collect(Collectors.toSet());
    }

    private void resetLobby() {
        inside.clear();
        styledCages.clear();
        for (Participant participant : session.alive()) {
            participant.player().ifPresent(this::prepareLobby);
        }
    }

    private void waitForPlayers() {
        try {
            arena.buildTick();
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "SkyWars could not build its arena", error);
            broadcast("arena-failed", null);
            session.transition(phase(Stage.FAILED));
            return;
        }
        if (arena.ready() && session.tournamentReady() && (!custom || hostRequested) && !api.status().drainRequested()
            && online().size() >= settings.minimum()
            && queuedParties.hasOpponents(online(), settings.mode().teamSize)) {
            session.transition(phase(Stage.CAGES));
        }
    }

    private Map<UUID, Participant> contenders() {
        return session.alive().stream().collect(Collectors.toMap(Participant::uuid, p -> p,
            (first, ignored) -> first, LinkedHashMap::new));
    }

    private void startCountdown() {
        session.assignTournamentTeams();
        var ready = contenders();
        assignmentChanged = false;
        var parties = new ArrayList<>(queuedParties.groups(ready.keySet(), settings.mode().teamSize));
        var assigned = new HashSet<UUID>();
        parties.forEach(assigned::addAll);
        for (Team team : session.teams().teams()) {
            var party = team.members().stream().filter(ready::containsKey)
                .filter(id -> !assigned.contains(id)).sorted().toList();
            parties.add(party);
            assigned.addAll(party);
        }
        ready.keySet().stream().filter(id -> !assigned.contains(id)).forEach(id -> parties.add(List.of(id)));
        roster = new CageRoster(settings.arena().spawnCount(), settings.mode().teamSize);
        roster.initialize(parties, online());

        mirrorCageTeams(ready.keySet());
        countdownEnd = settings.countdownSeconds() * 20L;
        displayedSecond = -1;
        syncCages(ready, 0);
    }

    private void mirrorCageTeams(Set<UUID> players) {
        cageTeams.clear();
        if (nativeTeams) {
            players.forEach(session.teams()::leave);
            players.forEach(this::syncTeam);
        }
    }

    private void syncTeam(UUID player) {
        if (!nativeTeams) {
            return;
        }
        int cage = roster.seat(player).cage();
        Team team = cageTeams.get(cage);
        if (team == null || team.members().isEmpty()) {
            cageTeams.put(cage, session.teams().create(player));
        } else {
            session.teams().join(team, player);
        }
    }

    private void syncCages(Map<UUID, Participant> ready, long ticks) {
        roster.retain(ready.keySet());
        inside.retainAll(ready.keySet());
        for (var entry : ready.entrySet()) {
            UUID id = entry.getKey();
            Participant participant = entry.getValue();
            if (roster.seat(id) == null) {
                roster.assign(id);
                syncTeam(id);
            }
            if (participant.state() == State.ALIVE && !inside.contains(id)) {
                participant.player().ifPresent(player -> {
                    if (seat(player)) {
                        inside.add(id);
                        countdownEnd = Math.max(countdownEnd, ticks + 20);
                    }
                });
            }
        }
    }

    private boolean seat(Player player) {
        CageRoster.Seat seat = roster.seat(player.getUniqueId());
        player.closeInventory();
        player.setGameMode(GameMode.ADVENTURE);
        player.setFallDistance(0);
        if (cages() && styledCages.add(seat.cage())) {
            try {
                arena.styleCage(seat.cage(), player);
            } catch (RuntimeException failure) {
                plugin.getLogger().log(Level.WARNING, "Could not style SkyWars spawn cage", failure);
            }
        }
        return player.teleport(arena.cageSpawn(seat.cage(), seat.position()));
    }

    private void countdown(long ticks) {
        Set<UUID> online = online();
        if (!session.tournamentReady() || assignmentChanged || !queuedParties.hasOpponents(online, settings.mode().teamSize)) {
            stopCountdown();
            return;
        }
        syncCages(contenders(), ticks);
        if (online.size() < settings.minimum() || roster.groups(online).size() < 2 || api.status().drainRequested()) {
            stopCountdown();
            return;
        }
        if (!inside.containsAll(online)) {
            stopCountdown();
            return;
        }
        if (ticks >= countdownEnd) {
            session.transition(phase(Stage.PLAYING));
            return;
        }
        long seconds = countdownRemaining(ticks);
        if (seconds != displayedSecond) {
            displayedSecond = seconds;
            for (UUID id : online) {
                Player player = plugin.getServer().getPlayer(id);
                if (player != null) {
                    player.showTitle(Title.title(text(player, "countdown", number("seconds", seconds)),
                        Component.empty(), Title.Times.times(Duration.ZERO, Duration.ofMillis(850), Duration.ofMillis(150))));
                    player.playSound(player, Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1.0f);
                }
            }
        }
    }

    private void stopCountdown() {
        hostRequested = false;
        broadcast("countdown-cancelled", null);
        session.transition(waitingPhase());
    }

    private long countdownRemaining(long ticks) {
        return Math.ceilDiv(Math.max(0, countdownEnd - ticks), 20);
    }

    private void release() {
        // The framework can merge undersized teams on entering IN_GAME. Cage teams are already locked.
        if (nativeTeams && contenders().keySet().stream().anyMatch(id ->
            session.teams().teamOf(id).orElse(null) != cageTeams.get(roster.seat(id).cage()))) {
            mirrorCageTeams(contenders().keySet());
        }
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            player.clearTitle();
            if (playingParticipant(player)) {
                arm(player);
            } else if (session.spectators().isSpectator(player)) {
                spectate(player);
            }
        }
        arena.releaseCages();
        broadcast("fight", Sound.BLOCK_NOTE_BLOCK_PLING);
    }

    private void arm(Player player) {
        player.closeInventory();
        player.getInventory().clear();
        player.setGameMode(GameMode.SURVIVAL);
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        var maxHealth = player.getAttribute(Attribute.MAX_HEALTH);
        if (maxHealth != null) {
            player.setHealth(maxHealth.getValue());
        }
        player.setFoodLevel(20);
        player.setSaturation(5);
        player.setFireTicks(0);
        player.setFallDistance(0);
        player.setLevel(0);
        player.setExp(0);
        menus.equip(player, settings.seed());
        if (settings.rockets() > 0) {
            player.getInventory().setChestplate(ItemStack.of(Material.ELYTRA));
            player.getInventory().addItem(ItemStack.of(Material.FIREWORK_ROCKET, settings.rockets()));
        }
        armed.add(player.getUniqueId());
    }

    private void play(long ticks) {
        double voidY = voidHeight(ticks);
        for (Participant participant : session.alive()) {
            Player player = participant.player().orElse(null);
            if (player != null && fighter(player) && player.getY() < voidY) {
                eliminate(player, EliminationCause.ENVIRONMENT, true);
            }
        }
        if (checkWinner()) {
            return;
        }
        for (var scheduled : settings.timeline().advance(ticks)) {
            switch (scheduled.event()) {
                case FIRST_REFILL -> refill(1);
                case SECOND_REFILL -> refill(2);
                case SUDDEN_DEATH -> suddenDeath(ticks);
                case TIME_LIMIT -> finish(List.of());
            }
        }
    }

    private double voidHeight(long ticks) {
        var hazard = settings.suddenDeath();
        double elapsedSeconds = risingSince < 0 ? 0 : (ticks - risingSince) / 20.0;
        return hazard.baseVoidY() + elapsedSeconds * hazard.risePerSecond();
    }

    private boolean checkWinner() {
        var remaining = roster.groups(contenders().keySet());
        if (remaining.size() > 1) {
            return false;
        }
        if (remaining.isEmpty()) {
            finish(List.of());
        } else {
            int winningCage = remaining.iterator().next();
            var winners = session.participants().stream().filter(p -> {
                var seat = roster.seat(p.uuid());
                return seat != null && seat.cage() == winningCage;
            }).toList();
            finish(winners);
        }
        return true;
    }

    private void finish(List<Participant> winners) {
        var winningIds = winners.stream().map(Participant::uuid).collect(java.util.stream.Collectors.toSet());
        for (var participant : session.participants().stream().filter(p -> roster.seat(p.uuid()) != null).toList()) {
            session.stat(participant.uuid(), "games_played", 1);
            if (!winningIds.isEmpty() && !winningIds.contains(participant.uuid())) {
                session.stat(participant.uuid(), "losses", 1);
            }
        }
        session.end(winners);
    }

    private void refill(int generation) {
        arena.refill(generation);
        broadcast("refill", Sound.BLOCK_CHEST_OPEN);
    }

    private void suddenDeath(long ticks) {
        var hazard = settings.suddenDeath();
        if (hazard.hazard() == SkyWarsSettings.Hazard.RISING_VOID) {
            risingSince = ticks;
            broadcast("void-rising", Sound.ENTITY_ENDER_DRAGON_GROWL);
        } else {
            arena.shrinkBorder(hazard.finalBorder(), hazard.shrinkSeconds());
            broadcast("border-shrinking", Sound.ENTITY_ENDER_DRAGON_GROWL);
        }
    }

    void eliminate(Player player, EliminationCause cause, boolean voidDeath) {
        if (!fighter(player)) {
            return;
        }
        if (voidDeath) {
            voidDeaths.add(player.getUniqueId());
        }
        session.participant(player.getUniqueId()).ifPresent(p -> session.eliminate(p, cause));
    }

    void eliminated(ParticipantEliminatedEvent event) {
        Participant victim = event.participant();
        var killer = event.killer().orElse(null);
        if (voidDeaths.remove(victim.uuid()) && killer != null) {
            session.stat(killer.uuid(), "void_kills", 1);
        }
        if (killer != null) {
            killer.player().ifPresent(player -> {
                player.playSound(player, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.8f, 1.1f);
                if (settings.vaults() && fighter(player) && event.cause() != EliminationCause.DISCONNECTED) {
                    var overflow = player.getInventory().addItem(ItemStack.of(Material.TRIAL_KEY));
                    overflow.values().forEach(item -> player.getWorld().dropItemNaturally(player.getLocation(), item));
                    tell(player, "vault-key");
                }
            });
        }
        victim.player().ifPresent(player -> {
            player.playSound(player, Sound.ENTITY_PLAYER_HURT, 0.65f, 0.8f);
            if (!player.isDead()) {
                player.getInventory().clear();
                spectate(player);
            }
        });
    }

    private void prepareLobby(Player player) {
        player.clearTitle();
        player.setGameMode(GameMode.ADVENTURE);
        if (!lobby.getWorld().equals(player.getWorld()) || player.getY() < lobby.getWorld().getMinHeight() + 5) {
            player.teleport(lobby);
        }
    }

    void joined(Player player) {
        if (pregame() && playingParticipant(player)) {
            prepareLobby(player);
        } else if (playing() && playingParticipant(player)) {
            if (!arena.contains(player.getWorld()) || !armed.contains(player.getUniqueId())) {
                seat(player);
            }
            if (armed.contains(player.getUniqueId())) {
                player.setGameMode(GameMode.SURVIVAL);
            } else {
                arm(player);
            }
        } else if (arena.ready() && !pregame() && session.spectators().isSpectator(player)) {
            spectate(player);
        }
        api.sidebars().show(player, viewer -> text(viewer, "sidebar.title"), this::sidebar, 10);
    }

    void quit(Player player) {
        queuedParties.leave(player.getUniqueId());
        inside.remove(player.getUniqueId());
        api.sidebars().hide(player);
    }

    private void spectate(Player player) {
        session.spectators().makeSpectator(player);
        player.teleport(arena.overlook());
    }

    private List<Component> sidebar(Player player) {
        var lines = new ArrayList<Component>();
        lines.add(text(player, "sidebar.mode", Placeholder.component("mode", text(player, "mode." + settings.mode().id)),
            Placeholder.component("loot", text(player, "loot." + settings.lootMode().name().toLowerCase(Locale.ROOT)))));
        int available = session.alive().size();
        lines.add(text(player, "sidebar.players", number("count", available)));
        long ticks = session.phaseTicks();
        if (playing()) {
            int kills = session.participant(player.getUniqueId()).map(Participant::kills).orElse(0);
            lines.add(text(player, "sidebar.kills", number("count", kills)));
            if (risingSince >= 0) {
                lines.add(text(player, "sidebar.void-height", number("height", (long) Math.floor(voidHeight(ticks)))));
            }
            settings.timeline().next().ifPresent(next -> lines.add(text(player, "sidebar.next",
                Placeholder.component("event", text(player, "event." + next.event().messageKey)),
                number("seconds", next.secondsRemaining(ticks)))));
        } else if (pregame()) {
            lines.add(text(player, "sidebar.kit", Placeholder.component("kit", menus.selectedName(player))));
            if (cages()) {
                lines.add(text(player, "sidebar.starting", number("seconds", countdownRemaining(ticks))));
            } else {
                lines.add(text(player, !arena.ready() ? "sidebar.building" : custom ? "sidebar.host" : "sidebar.waiting"));
            }
        } else {
            lines.add(text(player, "sidebar.ending"));
        }
        return List.copyOf(lines);
    }

    Component text(Player player, String key, TagResolver... values) {
        return SkyWarsText.text(api, player, key, values);
    }

    void tell(Player player, String key, TagResolver... values) {
        player.sendMessage(text(player, key, values));
    }

    private void broadcast(String key, Sound sound, TagResolver... values) {
        for (Player player : plugin.getServer().getOnlinePlayers()) {
            tell(player, key, values);
            if (sound != null) {
                player.playSound(player, sound, 0.8f, 1.0f);
            }
        }
    }

    void dispose() {
        plugin.getServer().getOnlinePlayers().forEach(api.sidebars()::hide);
        arena.dispose(lobby);
    }
}
