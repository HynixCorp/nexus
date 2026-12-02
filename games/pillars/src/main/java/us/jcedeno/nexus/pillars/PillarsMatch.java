package us.jcedeno.nexus.pillars;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.*;
import us.jcedeno.nexus.game.assignment.MatchAssignments;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.*;
import us.jcedeno.nexus.game.world.ChunkLoadQueue;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

final class PillarsMatch {
    final GameSession session;
    final NexusApi api;
    final World world;
    final Ring ring;
    private final PillarsRules rules;
    private final RandomGenerator random;
    private final DropAlerts alerts;
    private final GameMessages messages;
    private final ChunkLoadQueue<ChunkLoadQueue.Position> chunks;
    private final Map<UUID, Long> partyDeadlines = new HashMap<>();
    private final Map<UUID, Long> lastActivity = new HashMap<>();
    private final Map<UUID, Double> gravity = new HashMap<>();
    private long lobbyTick;
    private boolean requested;
    private UUID voidVictim;

    PillarsMatch(GameSession session, NexusApi api, PillarsRules rules, Ring ring, World world,
                 RandomGenerator random, DropAlerts alerts) {
        this.session = session;
        this.api = api;
        this.rules = rules;
        this.ring = ring;
        this.world = world;
        this.random = random;
        this.alerts = alerts;
        messages = new GameMessages(session.plugin());
        chunks = new ChunkLoadQueue<>(world, ring.chunks(), p -> p, 4);
        session.plugin().getServer().getPluginManager().registerEvents(new PillarsEvents(this), session.plugin());
    }

    void assignment(MatchAssignments.Arrival arrival) {
        if (!inLobby()) return;
        for (UUID member : arrival.party()) partyDeadlines.putIfAbsent(member, lobbyTick + rules.partyWait());
    }

    private boolean custom() { return api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME; }

    boolean host(Player player) {
        return custom() && (player.hasPermission("nexus.pillars.host")
            || api.context().ownerUuid().filter(player.getUniqueId().toString()::equalsIgnoreCase).isPresent());
    }

    private boolean inLobby() {
        return session.state() == GameState.GAME_STATE_WAITING || session.state() == GameState.GAME_STATE_STARTING;
    }

    int hostRequest(Player player, boolean start) {
        if (!host(player) || !inLobby() || (start && session.state() != GameState.GAME_STATE_WAITING)) {
            player.sendMessage(messages.text(player, "pillars.unavailable"));
            return 0;
        }
        requested = start;
        if (!start && session.state() == GameState.GAME_STATE_STARTING) session.transition(waiting());
        messages.broadcast(start ? "pillars.host-start" : "pillars.host-cancel");
        return 1;
    }

    private boolean ready() {
        lobbyTick++;
        partyDeadlines.entrySet().removeIf(entry -> entry.getValue() <= lobbyTick || session.participant(entry.getKey())
            .map(p -> p.state() == Participant.State.ALIVE).orElse(false));
        return partyDeadlines.isEmpty() && (!custom() || requested) && !api.status().drainRequested()
            && session.tournamentReady() && session.alive().size() >= rules.minimum()
            && session.alive().stream().allMatch(p -> p.state() == Participant.State.ALIVE);
    }

    Phase waiting() {
        return new WaitingPhase(session, this::play) {
            @Override public void onTick(long ticks) {
                try {
                    chunks.request();
                    for (var loaded = chunks.pollReady(); loaded != null; loaded = chunks.pollReady())
                        loaded.chunk().addPluginChunkTicket(session.plugin());
                } catch (RuntimeException failure) {
                    session.plugin().getLogger().log(java.util.logging.Level.SEVERE, "Could not prepare Pillars ring", failure);
                    session.end(List.of());
                    return;
                }
                if (chunks.exhausted() && PillarsMatch.this.ready()) session.transition(countdown());
            }
        };
    }

    private Phase countdown() {
        return new CountdownPhase(session, this::waiting, this::play) {
            @Override public void onTick(long ticks) {
                if (PillarsMatch.this.ready()) super.onTick(ticks);
                else {
                    requested = false;
                    session.transition(waiting());
                }
            }
        };
    }

    private Phase play() {
        return new Phase() {
            @Override public String id() { return "pillars"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            @Override public void onEnter() { begin(); }
            @Override public void onTick(long ticks) { tick(ticks); }
            @Override public void onExit() {
                world.getPlayers().forEach(PillarsMatch.this::restoreGravity);
                lastActivity.clear();
            }
        };
    }

    private void begin() {
        var roster = List.copyOf(session.alive());
        for (int i = 0; i < roster.size(); i++) {
            var participant = roster.get(i);
            var player = participant.player().orElseThrow();
            var id = player.getUniqueId();
            player.setGameMode(GameMode.SURVIVAL);
            player.getInventory().clear();
            player.clearActivePotionEffects();
            player.setFoodLevel(20);
            player.setHealth(player.getAttribute(Attribute.MAX_HEALTH).getValue());
            player.setFireTicks(0);
            player.setFallDistance(0);
            player.teleport(ring.spawn(world, i, roster.size()));
            player.getInventory().addItem(ItemStack.of(Material.WHITE_CONCRETE, rules.startingBlocks()));
            if (rules.modifier() == PillarsRules.Modifier.LOW_GRAVITY) {
                var attribute = player.getAttribute(Attribute.GRAVITY);
                gravity.put(id, attribute.getBaseValue());
                attribute.setBaseValue(rules.gravity());
            } else if (rules.modifier() == PillarsRules.Modifier.MACE_MADNESS) {
                player.getInventory().addItem(ItemStack.of(Material.MACE), ItemStack.of(Material.WIND_CHARGE, rules.charges()));
            }
            lastActivity.put(id, 0L);
            session.stat(id, "games_played", 1);
        }
        session.plugin().getServer().getOnlinePlayers().stream().filter(p -> !active(p)).forEach(p -> p.teleport(overlook()));
        messages.broadcast("pillars." + rules.modifier().key());
    }

    Location overlook() { return new Location(world, 0.5, rules.top() + 8, 0.5, 0, 35); }

    boolean active(Player p) { return lastActivity.containsKey(p.getUniqueId()); }

    void activity(Player p) {
        lastActivity.computeIfPresent(p.getUniqueId(), (id, previous) -> session.phaseTicks());
    }

    private void tick(long ticks) {
        for (Participant p : session.alive()) p.player().ifPresent(player -> {
            if (!world.equals(player.getWorld()) || player.getY() < rules.top() - rules.height()) {
                lose(player, true, GameSession.EliminationCause.ENVIRONMENT);
            } else {
                long idle = ticks - lastActivity.getOrDefault(p.uuid(), 0L);
                if (idle >= rules.afkTicks()) lose(player, false, GameSession.EliminationCause.DISQUALIFIED);
                else if (idle == rules.afkTicks() * 3 / 4) player.sendMessage(messages.text(player, "pillars.afk"));
            }
        });
        var survivors = List.copyOf(session.alive());
        if (survivors.size() <= 1 || ticks >= rules.limitTicks()) {
            var winners = survivors.size() == 1 ? survivors : List.<Participant>of();
            var seconds = GameSettings.of(session).integer("game.recycle-seconds", 5, 0, 3600);
            api.cosmetics().victory(winners.stream().flatMap(p -> p.player().stream()).toList(), Duration.ofSeconds(seconds));
            session.end(winners);
        } else if (ticks % rules.interval() == 0) {
            survivors.forEach(p -> p.player().ifPresent(this::deliver));
        }
    }

    private void deliver(Player player) {
        int draws = rules.modifier() == PillarsRules.Modifier.DOUBLE_ITEMS ? 2 : 1;
        for (int i = 0; i < draws; i++) {
            var stack = rules.pool().draw(random, rules.modifier() == PillarsRules.Modifier.ONLY_BLOCKS);
            var overflow = player.getInventory().addItem(stack);
            overflow.values().forEach(item -> world.dropItem(player.getLocation(), item));
            session.stat(player.getUniqueId(), "items_received", 1);
            if (alerts.enabled(player))
                player.sendActionBar(messages.text(player, "pillars.drop", Placeholder.component("item", stack.effectiveName())));
        }
    }

    void lose(Player player, boolean fell, GameSession.EliminationCause cause) {
        if (!active(player)) return;
        if (fell) voidVictim = player.getUniqueId();
        try {
            session.participant(player.getUniqueId()).ifPresent(p -> session.eliminate(p, cause));
        } finally {
            voidVictim = null;
        }
    }

    void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() != session) return;
        var victim = event.participant();
        lastActivity.remove(victim.uuid());
        if (victim.uuid().equals(voidVictim)) event.killer().ifPresent(p -> session.stat(p.uuid(), "void_kills", 1));
        victim.player().ifPresent(player -> {
            restoreGravity(player);
            var at = player.getLocation();
            event.killer().flatMap(Participant::player).ifPresent(killer -> api.cosmetics().kill(killer, player, at, true));
            api.cosmetics().death(player, at);
            player.getInventory().clear();
            if (!player.isDead() && event.cause() != GameSession.EliminationCause.DISCONNECTED) player.teleport(overlook());
        });
    }

    private void restoreGravity(Player player) {
        var previous = gravity.remove(player.getUniqueId());
        if (previous != null) player.getAttribute(Attribute.GRAVITY).setBaseValue(previous);
    }
}
