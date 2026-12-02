package us.jcedeno.nexus.woolbattle;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import com.google.protobuf.ByteString;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.game.GameMessages;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.CountdownPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.phase.WaitingPhase;
import us.jcedeno.nexus.proto.v1.GameState;

final class Match {
    final GameSession session;
    final NexusApi api;
    final Rules rules;
    final Arena arena;
    final Events events;
    private final boolean hosted;
    private final GameMessages messages;
    private final PaperPreferences.Watch preferences;
    private final Map<UUID, Perk> selections = new HashMap<>();
    private final Map<UUID, Life> lives = new HashMap<>();
    private final Map<String, Side> teamColors = new HashMap<>();
    private final Rosters rosters = new Rosters();
    private boolean arenaReady;
    private boolean startRequested;
    private long tick;

    Match(GameSession session, NexusApi api, Rules rules, Arena arena, boolean hosted) {
        this.session = session;
        this.api = api;
        this.rules = rules;
        this.arena = arena;
        this.hosted = hosted;
        events = new Events(this);
        messages = new GameMessages(session.plugin());
        var network = session.plugin().getServer().getServicesManager().load(PaperPreferences.class);
        preferences = network == null ? null : network.watch(session.plugin(), "woolbattle.perk", (p, state) -> {},
            (p, error) -> {});
    }

    Phase waiting() {
        return new WaitingPhase(session, this::battle) {
            @Override public void onTick(long ticks) {
                try {
                    if (!arenaReady) arenaReady = arena.prepare(session.plugin());
                } catch (RuntimeException failure) {
                    session.plugin().getLogger().log(Level.SEVERE, "Wool Battle arena preparation failed", failure);
                    session.end(List.of());
                    return;
                }
                if (arenaReady && canStart() && (!hosted || startRequested)) session.transition(countdown());
            }
        };
    }

    private Phase countdown() {
        return new CountdownPhase(session, this::waiting, this::battle) {
            @Override public void onTick(long ticks) {
                if (canStart()) super.onTick(ticks);
                else {
                    startRequested = false;
                    session.transition(waiting());
                }
            }
        };
    }

    private boolean canStart() {
        return session.alive().size() >= rules.minimum() && session.tournamentReady() && !api.status().drainRequested()
            && session.alive().stream().allMatch(p -> p.state() == Participant.State.ALIVE);
    }

    private Phase battle() {
        var sides = rosters.plan(session);
        return new Phase() {
            @Override public String id() { return "woolbattle"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            @Override public void onEnter() { begin(sides); }
            @Override public void onTick(long ticks) { update(ticks); }
            @Override public void onExit() { clearPerks(); }
        };
    }

    private void begin(List<List<UUID>> sides) {
        sides.forEach(side -> side.forEach(session.teams()::leave));
        session.teams().friendlyFire(false);
        for (int i = 0; i < sides.size(); i++) {
            var ids = sides.get(i);
            var side = Side.values()[i];
            var team = session.teams().create(ids.getFirst());
            teamColors.put("nxgame_" + team.id(), side);
            for (int seat = 0; seat < ids.size(); seat++) {
                UUID id = ids.get(seat);
                session.teams().join(team, id);
                session.stat(id, "games_played", 1);
                int slot = seat;
                session.participant(id).flatMap(Participant::player).ifPresent(player -> {
                    var life = new Life(side, slot, selection(player), rules.lives());
                    lives.put(id, life);
                    equip(player, life);
                    spawn(player, life);
                    tell(player, "ready", number("lives", life.remaining), component("side", messages.text(player, side.key())));
                });
            }
        }
        session.plugin().getServer().getOnlinePlayers().stream().filter(p -> life(p) == null)
            .forEach(p -> p.teleport(arena.gallery()));
        messages.broadcast("woolbattle.begin");
    }

    private void equip(Player player, Life life) {
        var inventory = player.getInventory();
        inventory.clear();
        inventory.setItem(0, tool(Material.SHEARS));
        inventory.setItem(1, tool(Material.STICK));
        inventory.setItem(2, tool(Material.BOW));
        inventory.setItem(3, ItemStack.of(Material.WIND_CHARGE));
        inventory.setItem(8, ItemStack.of(Material.ARROW));
        if (life.perk.tool != null) inventory.setItem(4, tool(life.perk.tool));
        inventory.setHeldItemSlot(0);
    }

    private static ItemStack tool(Material material) {
        var item = ItemStack.of(material);
        item.editMeta(meta -> meta.setUnbreakable(true));
        return item;
    }

    private void spawn(Player player, Life life) {
        life.spawn(tick, rules.protectionTicks());
        player.setGameMode(GameMode.SURVIVAL);
        player.setAllowFlight(false);
        player.teleport(arena.spawn(life.side, life.seat));
        player.setVelocity(new Vector());
        player.setFallDistance(0);
    }

    private void update(long ticks) {
        tick = ticks;
        arena.restore(tick);
        if (tick == 1 || tick % 20 == 0) syncTeamColors();
        for (Participant p : session.alive()) {
            if (p.state() != Participant.State.ALIVE) continue;
            p.player().ifPresent(player -> {
                if (!active(player)) return;
                var life = life(player);
                if (arena.fallen(player.getLocation())) {
                    knockout(player);
                    return;
                }
                refill(player, Material.ARROW, life.arrowReady, 8);
                refill(player, Material.WIND_CHARGE, life.windReady, 3);
                if (life.perk == Perk.DOUBLE_JUMP && !player.getAllowFlight() && life.ready(tick)
                    && player.getLocation().subtract(0, .1, 0).getBlock().getType().isSolid()) player.setAllowFlight(true);
                if (tick % 20 == 0) player.sendActionBar(messages.text(player, "woolbattle.hud",
                    number("lives", life.remaining), number("kills", p.kills()),
                    component("perk", messages.text(player, life.perk.key()))));
            });
        }
        if (!playing()) return;
        var contenders = session.alive().stream().map(p -> lives.get(p.uuid()).side).distinct().toList();
        if (contenders.size() <= 1) finish(contenders.isEmpty() ? null : contenders.getFirst());
        else if (tick >= rules.matchTicks()) finish(null);
    }

    private void syncTeamColors() {
        // TeamControls creates the Paper teams, and NexusCore's identity composer honors them.
        var server = session.plugin().getServer();
        var locale = server.getConsoleSender();
        server.getOnlinePlayers().stream().map(Player::getScoreboard).distinct().forEach(board ->
            teamColors.forEach((id, side) -> {
                var team = board.getTeam(id);
                if (team == null) return;
                if (team.color() != side.color) team.color(side.color);
                var prefix = messages.text(locale, "woolbattle.team-prefix", component("side", messages.text(locale, side.key())));
                if (!team.prefix().equals(prefix)) team.prefix(prefix);
            }));
    }

    private void refill(Player player, Material material, long ready, int slot) {
        if (tick < ready) return;
        var inventory = player.getInventory();
        // A projectile may be fired from the offhand, where contains() does not look.
        if (inventory.contains(material) || inventory.getItemInOffHand().getType() == material) return;
        if (inventory.getItem(slot) == null) inventory.setItem(slot, ItemStack.of(material));
        else inventory.addItem(ItemStack.of(material));
    }

    void knockout(Player player) {
        if (!active(player)) return;
        var life = life(player);
        session.stat(player.getUniqueId(), "lives_lost", 1);
        life.remaining--;
        Location at = player.getLocation();
        api.cosmetics().death(player, at);
        if (life.remaining == 0) {
            session.participant(player.getUniqueId()).ifPresent(p -> session.eliminate(p, GameSession.EliminationCause.ENVIRONMENT));
            if (!player.isDead()) player.teleport(arena.gallery());
            return;
        }
        session.stat(player.getUniqueId(), "deaths", 1);
        var history = session.consumeHitHistory(player.getUniqueId());
        if (!history.isEmpty()) {
            UUID killer = history.getFirst();
            session.stat(killer, "kills", 1);
            for (UUID assist : history.subList(1, history.size())) session.stat(assist, "assists", 1);
            session.participant(killer).ifPresent(p -> {
                p.player().ifPresent(attacker -> api.cosmetics().kill(attacker, player, at, false));
                messages.broadcast("woolbattle.knockout", unparsed("killer", p.name()), unparsed("victim", player.getName()));
            });
        }
        tell(player, "lost-life", number("lives", life.remaining));
        if (player.isDead()) life.respawning = true;
        else spawn(player, life);
    }

    void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() != session || !playing()) return;
        var victim = event.participant();
        var life = lives.get(victim.uuid());
        if (life == null) return;
        if (life.remaining > 0) {
            session.stat(victim.uuid(), "lives_lost", life.remaining);
            life.remaining = 0;
        }
        life.clearHook();
        victim.player().ifPresent(player -> event.killer().flatMap(Participant::player)
            .ifPresent(killer -> api.cosmetics().kill(killer, player, player.getLocation(), true)));
        if (session.alive().stream().noneMatch(p -> lives.get(p.uuid()).side == life.side)) {
            for (Player viewer : session.plugin().getServer().getOnlinePlayers()) {
                tell(viewer, "team-out", component("side", messages.text(viewer, life.side.key())));
            }
        }
    }

    private void finish(Side winning) {
        var winners = session.participants().stream().filter(p -> winning != null && lives.containsKey(p.uuid())
            && lives.get(p.uuid()).side == winning).toList();
        if (winning != null) {
            for (UUID id : lives.keySet()) {
                if (lives.get(id).side != winning) session.stat(id, "losses", 1);
            }
        }
        var connected = winners.stream().flatMap(p -> p.player().stream()).toList();
        for (Player player : connected) {
            var life = life(player);
            if (active(player)) {
                player.teleport(arena.spawn(life.side, life.seat));
                player.setVelocity(new Vector());
            }
        }
        api.cosmetics().victory(connected, Duration.ofSeconds(GameSettings.of(session).integer("game.recycle-seconds", 6, 0, 3600)));
        session.end(winners);
    }

    private void clearPerks() {
        events.clearProjectiles();
        lives.values().forEach(Life::clearHook);
        for (Participant p : session.alive()) {
            p.player().ifPresent(player -> {
                player.setFlying(false);
                player.setAllowFlight(false);
            });
        }
        arena.restore(Long.MAX_VALUE);
    }

    void joined(Player player) {
        if (playing() || session.state() == GameState.GAME_STATE_ENDING) {
            if (life(player) == null || session.spectators().isSpectator(player)) {
                player.teleport(arena.gallery());
            } else if (!arena.contains(player.getWorld())) {
                spawn(player, life(player));
            }
        } else if (!session.spectators().isSpectator(player)) {
            player.getInventory().clear();
            player.setGameMode(GameMode.ADVENTURE);
            tell(player, "welcome");
        }
    }

    void departed(Player player) {
        rosters.departed(player.getUniqueId());
        var life = life(player);
        if (life != null) life.clearHook();
    }

    void assigned(Arrival arrival) {
        if (waitingForPlayers()) rosters.arrived(arrival, rules.teamSize());
    }

    boolean host(Player player) {
        return hosted && (player.hasPermission("nexus.woolbattle.host") || api.context().ownerUuid()
            .filter(player.getUniqueId().toString()::equals).isPresent());
    }

    int start(Player player) {
        if (!host(player) || session.state() != GameState.GAME_STATE_WAITING) return tell(player, "host-unavailable");
        if (!canStart()) return tell(player, "host-minimum", number("count", rules.minimum()));
        startRequested = true;
        return tell(player, "host-start");
    }

    int cancel(Player player) {
        if (!host(player) || !waitingForPlayers() || !startRequested) return tell(player, "host-unavailable");
        startRequested = false;
        if (session.state() == GameState.GAME_STATE_STARTING) session.transition(waiting());
        messages.broadcast("woolbattle.host-cancel");
        return 1;
    }

    int select(Player player, Perk perk) {
        if (!waitingForPlayers() || session.spectators().isSpectator(player)) return tell(player, "perk-locked");
        if (perk == null) {
            tell(player, "perk-current", component("perk", messages.text(player, selection(player).key())));
            for (Perk choice : Perk.values()) tell(player, "perk-option", unparsed("id", choice.id),
                component("perk", messages.text(player, choice.key() + "-details")));
            return 1;
        }
        selections.put(player.getUniqueId(), perk);
        if (preferences != null) {
            Schedulers.onMain(session.plugin(), preferences.save(player, 0, ByteString.copyFromUtf8(perk.id)),
                (saved, error) -> {
                    if (error != null && player.isOnline() && selections.get(player.getUniqueId()) == perk) tell(player, "perk-save-failed");
                });
        }
        return tell(player, "perk-selected", component("perk", messages.text(player, perk.key())));
    }

    private Perk selection(Player player) {
        var chosen = selections.get(player.getUniqueId());
        if (chosen != null) return chosen;
        if (preferences == null) return Perk.DOUBLE_JUMP;
        return preferences.snapshot(player).flatMap(state -> state.getDocumentsList().stream()
            .filter(doc -> doc.getSlot() == 0).findFirst()).flatMap(doc -> Perk.find(doc.getData().toStringUtf8()))
            .orElse(Perk.DOUBLE_JUMP);
    }

    boolean playing() { return session.state() == GameState.GAME_STATE_IN_GAME; }
    private boolean waitingForPlayers() {
        return session.state() == GameState.GAME_STATE_WAITING || session.state() == GameState.GAME_STATE_STARTING;
    }

    Life life(Player player) { return lives.get(player.getUniqueId()); }
    long tick() { return tick; }

    boolean active(Player player) {
        var life = life(player);
        return playing() && arena.contains(player.getWorld()) && life != null && life.remaining > 0 && !life.respawning
            && session.participant(player.getUniqueId()).filter(p -> p.state() == Participant.State.ALIVE).isPresent();
    }

    boolean opponents(Player attacker, Player victim) {
        return active(attacker) && active(victim) && life(attacker).side != life(victim).side
            && tick >= life(attacker).protectedUntil && tick >= life(victim).protectedUntil;
    }

    Location respawnLocation(Player player) {
        var life = life(player);
        return life != null && life.remaining > 0 && playing() ? arena.spawn(life.side, life.seat) : arena.gallery();
    }

    void respawned(Player player) {
        var life = life(player);
        if (life != null && life.respawning && playing()) {
            life.respawning = false;
            spawn(player, life);
        }
    }

    int tell(Player player, String key, TagResolver... tags) {
        player.sendMessage(messages.text(player, "woolbattle." + key, tags));
        return 1;
    }

    static TagResolver number(String name, long value) { return unparsed(name, Long.toString(value)); }
}
