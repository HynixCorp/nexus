package us.jcedeno.nexus.defusal;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.game.GameMessages;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.CountdownPhase;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.phase.WaitingPhase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

final class DefusalMatch {
    private final GameSession session;
    private final NexusApi api;
    private final DefusalRules rules;
    private final Breakwater arena;
    private final Location lobby;
    private final GameMessages messages;
    private final DefusalGear gear;
    private final DefusalCombat combat;
    private final DefusalGrenades grenades;
    private final SpectatorPreference spectators;
    private final DefusalRoster roster = new DefusalRoster();
    private final boolean hosted;
    private final Map<UUID, DefusalLoadout> loadouts = new HashMap<>();
    private final Map<UUID, Integer> seats = new LinkedHashMap<>();
    private DefusalScore score;
    private DefusalRound round;
    private Location actionOrigin;
    private Location droppedAt;
    private ItemDisplay marker;
    private boolean requested;
    private long clock;
    private long nextRound;
    private boolean cameraChange;

    DefusalMatch(GameSession session, NexusApi api, DefusalRules rules, Breakwater arena, Location lobby) {
        this.session = session;
        this.api = api;
        this.rules = rules;
        this.arena = arena;
        this.lobby = lobby;
        hosted = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        messages = new GameMessages(session.plugin());
        gear = new DefusalGear(new NamespacedKey(session.plugin(), "equipment"), rules, messages);
        combat = new DefusalCombat(this);
        grenades = new DefusalGrenades(this);
        spectators = new SpectatorPreference(session.plugin(), messages);
        session.plugin().getServer().getPluginManager().registerEvents(new DefusalEvents(this), session.plugin());
        api.status().metadata("defusal.competitive", Boolean.toString(rules.competitive()));
    }

    Phase waiting() {
        return new WaitingPhase(session, this::play) {
            @Override public void onTick(long ticks) {
                try {
                    if (!arena.prepare() || !canStart() || hosted && !requested) return;
                } catch (RuntimeException error) {
                    session.plugin().getLogger().log(Level.SEVERE, "Could not prepare Breakwater Depot", error);
                    session.end(List.of());
                    return;
                }
                session.transition(new CountdownPhase(session, DefusalMatch.this::waiting, DefusalMatch.this::play) {
                    @Override public void onTick(long elapsed) {
                        if (canStart()) super.onTick(elapsed);
                        else {
                            requested = false;
                            session.transition(waiting());
                        }
                    }
                });
            }
        };
    }

    private boolean canStart() {
        var alive = session.alive();
        return !api.status().drainRequested() && session.tournamentReady() && alive.size() >= rules.minimum()
            && alive.stream().allMatch(p -> p.state() == Participant.State.ALIVE);
    }

    boolean host(Player player) {
        return hosted && (player.hasPermission("nexus.defusal.host")
            || api.context().ownerUuid().filter(player.getUniqueId().toString()::equalsIgnoreCase).isPresent());
    }

    int start(Player player) {
        if (!host(player) || session.state() != GameState.GAME_STATE_WAITING || !canStart()) return reply(player, "host-unavailable");
        requested = true;
        return reply(player, "host-start");
    }

    int cancel(Player player) {
        if (!host(player) || !requested || !pregame()) return reply(player, "host-unavailable");
        requested = false;
        session.transition(waiting());
        return reply(player, "host-cancel");
    }

    private Phase play() {
        return new Phase() {
            @Override public String id() { return "defusal"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            @Override public void onEnter() { begin(); }
            @Override public void onTick(long ticks) { tick(ticks); }
            @Override public void onExit() { cleanRound(); }
        };
    }

    private void begin() {
        Map<UUID, DefusalTeam> partition = roster.lock(session);
        score = new DefusalScore(rules, partition);
        for (var team : DefusalTeam.values()) {
            int seat = 0;
            for (var member : partition.entrySet()) {
                if (member.getValue() != team) continue;
                seats.put(member.getKey(), seat++);
                session.stat(member.getKey(), "games_played", 1);
            }
        }
        openRound();
    }

    private void openRound() {
        cleanRound();
        if (score.swapIfHalftime()) messages.broadcast("defusal.halftime");
        Map<UUID, DefusalTeam> online = new LinkedHashMap<>();
        for (var id : seats.keySet()) {
            if (player(id) != null && session.participant(id).map(p -> p.state() == Participant.State.ALIVE).orElse(false)) {
                online.put(id, score.team(id));
            }
        }
        if (online.isEmpty()) {
            session.end(List.of());
            return;
        }
        round = new DefusalRound(rules.timing(), score.attackers(), online, clock);
        online.keySet().forEach(id -> prepare(player(id)));
        messages.broadcast("defusal.buy-start", number("round", score.roundNumber()), number("seconds", seconds(rules.timing().buy())));
    }

    private void prepare(Player player) {
        UUID id = player.getUniqueId();
        camera(player, null);
        session.spectators().remove(player);
        player.setGameMode(GameMode.ADVENTURE);
        player.setFlying(false);
        player.setAllowFlight(false);
        player.getInventory().clear();
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        player.setHealth(player.getAttribute(Attribute.MAX_HEALTH).getValue());
        player.setFoodLevel(20);
        player.setSaturation(20);
        player.setFireTicks(0);
        player.setFreezeTicks(0);
        player.setFallDistance(0);
        player.setVelocity(new org.bukkit.util.Vector());
        player.teleport(arena.spawn(round.attacker(id), seats.get(id)));
        var loadout = new DefusalLoadout(rules.weapons().get("rivet"));
        loadouts.put(id, loadout);
        gear.equip(player, loadout, "rivet");
        player.getInventory().setHeldItemSlot(DefusalGear.WEAPON_SLOT);
        if (id.equals(round.carrier())) gear.charge(player);
        player.sendMessage(text(player, round.attacker(id) ? "attack" : "defend"));
    }

    private void cleanRound() {
        grenades.clear();
        clearMarker();
        loadouts.clear();
        actionOrigin = null;
        for (UUID id : seats.keySet()) session.consumeHitHistory(id);
    }

    private void tick(long now) {
        clock = now;
        if (round == null) return;
        if (round.state() == DefusalRound.State.COMPLETE) {
            if (now >= nextRound) openRound();
            return;
        }
        var before = round.channel();
        var change = round.tick(now, this::valid);
        switch (change) {
            case NONE -> {}
            case LIVE -> messages.broadcast("defusal.live");
            case PLANTED -> planted(before);
            case DEFUSED -> {
                objective(before.actor(), "defuse", rules.economy().defuse());
                finishRound();
                return;
            }
            case INTERRUPTED -> interrupted(before.actor());
            case COMPLETE -> {
                finishRound();
                return;
            }
        }
        if (round.fighting()) {
            recover();
            grenades.tick(now);
            loadouts.forEach((id, loadout) -> loadout.tick(rules.weapons().get(loadout.weapon()), now));
        }
        if (now % 5 == 0) {
            for (var viewer : session.plugin().getServer().getOnlinePlayers()) {
                if (living(viewer)) hud(viewer);
                else if (!viewer.isDead()) spectate(viewer);
            }
        }
    }

    private void hud(Player viewer) {
        UUID id = viewer.getUniqueId();
        var channel = round.channel();
        if (channel != null && channel.actor().equals(id)) {
            viewer.sendActionBar(text(viewer, round.state() == DefusalRound.State.PLANTED ? "defusing" : "planting",
                number("seconds", seconds(channel.endsAt() - clock))));
            return;
        }
        var loadout = loadout(viewer);
        viewer.sendActionBar(text(viewer, "hud", component("phase", text(viewer, "phase." + key(round.state()))),
            number("seconds", seconds(round.deadline() - clock)), number("money", score.balance(id)),
            number("ammo", loadout.ammo()), number("ember", score.wins(DefusalTeam.EMBER)),
            number("tide", score.wins(DefusalTeam.TIDE))));
    }

    int shop(Player player) {
        if (!canBuy(player)) return reply(player, "shop-closed");
        player.sendMessage(text(player, "shop", number("money", score.balance(player.getUniqueId()))));
        for (var id : DefusalGear.PRODUCTS) {
            if (id.equals("kit") && round.attacker(player.getUniqueId())) continue;
            player.sendMessage(text(player, "shop-entry", component("item", text(player, "item." + id)),
                number("price", gear.price(id))).clickEvent(ClickEvent.runCommand("/defusal buy " + id)));
        }
        return 1;
    }

    int buy(Player player, String item) {
        if (!canBuy(player)) return reply(player, "shop-closed");
        UUID id = player.getUniqueId();
        if (item.equals("kit") && round.attacker(id)) return reply(player, "kit-unavailable");
        var loadout = loadout(player);
        if (loadout.owned(item) || rules.weapons().containsKey(item) && !loadout.weapon().equals("rivet")) {
            return reply(player, "already-bought");
        }
        if (!score.spend(id, gear.price(item))) return reply(player, "no-money");
        gear.give(player, loadout, item);
        return reply(player, "bought", component("item", text(player, "item." + item)), number("money", score.balance(id)));
    }

    int reload(Player player) {
        if (!fighting() || !living(player)) return 0;
        var loadout = loadout(player);
        if (!loadout.reload(rules.weapons().get(loadout.weapon()), clock)) return 0;
        interrupt(player);
        return reply(player, "reload");
    }

    void use(Player player, ItemStack item) {
        String id = gear.id(item);
        if (id == null || !fighting() || !living(player)) return;
        if (id.equals(loadout(player).weapon())) combat.fire(player);
        else if (id.equals(DefusalGear.CHARGE) || id.equals("kit")) objectiveAction(player);
        else if (Set.of("concussion", "smoke", "flash").contains(id)) grenades.toss(player, id, item.getType());
    }

    int objectiveAction(Player player) {
        if (!living(player) || !fighting()) return 0;
        var target = arena.siteAt(player.getLocation());
        var loadout = loadout(player);
        if (!round.start(player.getUniqueId(), target, loadout.owned("kit"), clock)) return reply(player, "objective-unavailable");
        actionOrigin = player.getLocation();
        return reply(player, round.state() == DefusalRound.State.PLANTED ? "defuse-start" : "plant-start");
    }

    private boolean valid(DefusalRound.Channel channel) {
        Player player = player(channel.actor());
        if (player == null || !living(player) || actionOrigin.getWorld() != player.getWorld()) return false;
        var position = player.getLocation();
        return position.distanceSquared(actionOrigin) <= .25 && arena.siteAt(position) == channel.site();
    }

    void interrupt(Player player) {
        if (round != null && round.cancel(player.getUniqueId())) interrupted(player.getUniqueId());
    }

    private void interrupted(UUID actor) {
        actionOrigin = null;
        Player player = player(actor);
        if (player != null) reply(player, "interrupted");
    }

    private void planted(DefusalRound.Channel channel) {
        Player actor = player(channel.actor());
        if (actor != null) actor.getInventory().setItem(DefusalGear.CHARGE_SLOT, null);
        marker(arena.center(channel.site()), Material.RESPAWN_ANCHOR);
        objective(channel.actor(), "plant", rules.economy().plant());
        messages.broadcast("defusal.planted", unparsed("site", channel.site().name()));
        arena.world().playSound(arena.center(channel.site()), Sound.BLOCK_RESPAWN_ANCHOR_CHARGE, 2, 1.4f);
    }

    private void objective(UUID id, String verb, int reward) {
        score.credit(id, reward);
        session.stat(id, verb + "s", 1);
        Player actor = player(id);
        if (actor != null) cosmetics().objective(actor, arena.center(round.site()), verb);
    }

    private void finishRound() {
        var result = round.result();
        var winner = result.winner();
        if (result.reason() == DefusalRound.Reason.DETONATION) {
            var at = arena.center(round.site());
            arena.world().spawnParticle(Particle.EXPLOSION_EMITTER, at, 1);
            arena.world().playSound(at, Sound.ENTITY_GENERIC_EXPLODE, 3, .8f);
        }
        grenades.clear();
        clearMarker();
        nextRound = clock + rules.timing().intermission();
        boolean complete = score.finishRound(winner);
        for (var viewer : session.plugin().getServer().getOnlinePlayers()) {
            viewer.sendMessage(text(viewer, "round-result", component("team", text(viewer, "team." + key(winner))),
                component("reason", text(viewer, "reason." + key(result.reason()))),
                number("ember", score.wins(DefusalTeam.EMBER)), number("tide", score.wins(DefusalTeam.TIDE))));
        }
        seats.keySet().stream().filter(id -> score.team(id) == winner).forEach(id -> session.stat(id, "rounds_won", 1));
        if (complete) {
            var winners = seats.keySet().stream().filter(id -> score.team(id) == winner).flatMap(id -> session.participant(id).stream()).toList();
            seats.keySet().stream().filter(id -> score.team(id) != winner).forEach(id -> session.stat(id, "losses", 1));
            cosmetics().victory(winners.stream().flatMap(w -> w.player().stream()).toList(), Duration.ofSeconds(5));
            session.end(winners);
        }
    }

    private void marker(Location at, Material item) {
        clearMarker();
        marker = arena.world().spawn(at.clone().add(0, .2, 0), ItemDisplay.class, display -> {
            display.setPersistent(false);
            display.setItemStack(ItemStack.of(item));
            display.setGlowing(true);
        });
    }

    private void clearMarker() {
        if (marker != null) marker.remove();
        marker = null;
        droppedAt = null;
    }

    private void recover() {
        if (droppedAt == null) return;
        for (var candidate : arena.world().getPlayers()) {
            if (living(candidate) && candidate.getLocation().distanceSquared(droppedAt) < 2.25
                && round.collect(candidate.getUniqueId())) {
                gear.charge(candidate);
                clearMarker();
                reply(candidate, "recovered");
                return;
            }
        }
    }

    private boolean out(Player player) {
        UUID id = player.getUniqueId();
        if (!playing() || round == null || round.state() == DefusalRound.State.COMPLETE || !round.alive(id)) return false;
        var at = player.getLocation();
        boolean dropped = id.equals(round.carrier());
        interrupt(player);
        round.remove(id);
        if (dropped) {
            if (!arena.playable(at)) at = arena.spawn(true, seats.get(id));
            marker(at, Material.RESPAWN_ANCHOR);
            droppedAt = at;
        }
        return true;
    }

    void death(Player player) {
        if (!out(player)) return;
        UUID id = player.getUniqueId();
        session.stat(id, "deaths", 1);
        var credits = session.consumeHitHistory(id);
        var killer = credits.isEmpty() ? null : player(credits.getFirst());
        if (!credits.isEmpty()) {
            UUID attacker = credits.getFirst();
            session.stat(attacker, "kills", 1);
            score.credit(attacker, rules.economy().kill());
            for (UUID helper : credits.subList(1, credits.size())) session.stat(helper, "assists", 1);
            if (killer != null) {
                boolean critical = combat.headshot(player, killer);
                if (critical) session.stat(attacker, "headshots", 1);
                cosmetics().kill(killer, player, player.getLocation(), false);
            }
        }
        cosmetics().death(player, player.getLocation());
        messages.death(player.getName(), Optional.ofNullable(killer).map(Player::getName));
        reply(player, "death");
    }

    void quit(Player player) {
        UUID id = player.getUniqueId();
        roster.quit(id);
        if (out(player)) session.consumeHitHistory(id);
    }

    void disconnected(UUID id) {
        if (playing() && seats.containsKey(id)) {
            // The generic session counts reconnect-grace expiry as a death; Defusal counts actual round deaths.
            session.stat(id, "deaths", -1);
        }
    }

    void entered(Player player) {
        if (pregame()) {
            if (player.getWorld() == arena.world()) player.teleport(lobby);
            reply(player, "welcome");
        } else if (playing() && !living(player)) {
            spectate(player);
        }
    }

    Location respawn() { return lobby.clone(); }

    int autoSpectate(Player player, boolean enabled) {
        spectators.set(player, enabled);
        return 1;
    }

    int spectate(Player viewer, String name) {
        if (!playing() || living(viewer)) return 0;
        Player target = session.plugin().getServer().getPlayerExact(name);
        if (target == null || !mayWatch(viewer, target)) return reply(viewer, "spectate-unavailable");
        spectate(viewer, target);
        return reply(viewer, "spectating", component("player", target.displayName()));
    }

    void spectate(Player viewer) {
        if (!playing() || living(viewer) || viewer.isDead()) return;
        if (viewer.getSpectatorTarget() instanceof Player player && mayWatch(viewer, player)) return;
        Player target = spectators.autoFollow(viewer) ? arena.world().getPlayers().stream()
            .filter(player -> mayWatch(viewer, player)).findFirst().orElse(null) : null;
        spectate(viewer, target);
    }

    private void spectate(Player viewer, Player target) {
        if (!session.spectators().isSpectator(viewer) || viewer.getGameMode() != GameMode.SPECTATOR) {
            session.spectators().makeSpectator(viewer);
        }
        camera(viewer, target);
        if (target == null && viewer.getWorld() != lobby.getWorld()) viewer.teleport(lobby);
    }

    private void camera(Player viewer, Player target) {
        if (viewer.getGameMode() != GameMode.SPECTATOR) return;
        if (target == null && viewer.getSpectatorTarget() == null) return;
        cameraChange = true;
        try {
            if (target != null && viewer.getWorld() != target.getWorld()) viewer.teleport(target.getLocation());
            viewer.setSpectatorTarget(target);
        } finally {
            cameraChange = false;
        }
    }

    boolean mayWatch(Player viewer, Player target) { return !living(viewer) && living(target) && teammates(viewer, target); }
    boolean cameraChange() { return cameraChange; }
    boolean canBuy(Player player) { return living(player) && round.state() == DefusalRound.State.BUY; }
    boolean living(Player player) {
        return playing() && round != null && round.alive(player.getUniqueId()) && !player.isDead()
            && player.getWorld() == arena.world() && player.getGameMode() != GameMode.SPECTATOR;
    }
    boolean teammates(Player a, Player b) {
        return score != null && seats.containsKey(a.getUniqueId()) && seats.containsKey(b.getUniqueId())
            && score.team(a.getUniqueId()) == score.team(b.getUniqueId());
    }
    boolean fighting() { return playing() && round != null && round.fighting(); }
    boolean playing() { return session.state() == GameState.GAME_STATE_IN_GAME; }
    boolean pregame() { return session.state() == GameState.GAME_STATE_WAITING || session.state() == GameState.GAME_STATE_STARTING; }
    boolean inArena(Player player) { return player.getWorld() == arena.world(); }
    boolean playable(Location target) { return arena.playable(target); }
    Player player(UUID id) { return id == null ? null : session.plugin().getServer().getPlayer(id); }
    DefusalLoadout loadout(Player player) { return loadouts.get(player.getUniqueId()); }
    DefusalCombat combat() { return combat; }
    DefusalGrenades grenades() { return grenades; }
    DefusalGear gear() { return gear; }
    DefusalRoster roster() { return roster; }
    DefusalRules rules() { return rules; }
    CosmeticHooks cosmetics() { return api.cosmetics(); }
    long clock() { return clock; }

    private Component text(Player player, String key, TagResolver... args) { return messages.text(player, "defusal." + key, args); }
    private int reply(Player player, String key, TagResolver... args) {
        player.sendMessage(text(player, key, args));
        return 1;
    }

    private static TagResolver number(String key, long value) { return unparsed(key, Long.toString(value)); }
    private static String key(Enum<?> value) { return value.name().toLowerCase(Locale.ROOT); }
    private static long seconds(long ticks) { return (Math.max(0, ticks) + 19) / 20; }
}
