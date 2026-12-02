package us.jcedeno.nexus.murdermystery;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import java.util.random.RandomGenerator;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.murdermystery.MatchItems.Kind;
import us.jcedeno.nexus.murdermystery.RoleDraft.Role;
import us.jcedeno.nexus.murdermystery.Round.Bow;
import us.jcedeno.nexus.murdermystery.Round.Loss;
import us.jcedeno.nexus.murdermystery.Round.LossType;
import us.jcedeno.nexus.murdermystery.Round.Weapon;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import static us.jcedeno.nexus.murdermystery.MatchText.key;
import static us.jcedeno.nexus.murdermystery.MatchText.number;

/** Translates gameplay decisions into Paper player state and Nexus lifecycle and stat updates. */
final class MurderMysteryMatch {
    private static final Title.Times REVEAL = Title.Times.times(
        Duration.ofMillis(150), Duration.ofSeconds(3), Duration.ofMillis(350));

    private static final class Input {
        final Map<Kind, Long> cooldowns = new EnumMap<>(Kind.class);
        long lastActivity;
        long protectedUntil;
        boolean warned;
    }

    private final JavaPlugin plugin;
    private final NexusApi api;
    private final GameSession session;
    private final MatchSettings settings;
    private final MansionArena arena;
    private final MatchText text;
    private final MatchItems items;
    private final MansionProps props;
    private final MatchPickups pickups;
    final MatchCombat combat;
    private final RandomGenerator random = RandomGenerator.getDefault();
    private final RoleDraft draft = new RoleDraft(random);
    private final Map<UUID, Input> inputs = new HashMap<>();
    private final Map<UUID, Location> respawns = new HashMap<>();
    private final Location lobby;
    private final boolean custom;
    private Round round;
    private boolean hostRequested;
    private boolean finished;

    MurderMysteryMatch(JavaPlugin plugin, NexusApi api, GameSession session, MatchSettings settings, MansionArena arena) {
        this(plugin, api, session, settings, arena, new MansionProps());
    }

    MurderMysteryMatch(JavaPlugin plugin, NexusApi api, GameSession session, MatchSettings settings, MansionArena arena,
                       MansionProps props) {
        this.plugin = plugin;
        this.api = api;
        this.session = session;
        this.settings = settings;
        this.arena = arena;
        this.props = props;
        this.pickups = new MatchPickups(props, random);
        this.items = new MatchItems(plugin);
        this.text = new MatchText(api);
        this.combat = new MatchCombat(this, api, settings.weapons(), items, props);
        this.lobby = plugin.getServer().getWorlds().getFirst().getSpawnLocation();
        this.custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
    }

    Phase waiting() {
        return new Phase() {
            @Override public String id() { return "waiting"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_WAITING; }

            @Override
            public void onTick(long ticks) {
                try {
                    arena.buildTick();
                } catch (RuntimeException failure) {
                    plugin.getLogger().log(Level.SEVERE, "Could not generate Murder Mystery mansion", failure);
                    broadcast("arena-failed");
                    finished = true;
                    session.end(List.of());
                    return;
                }
                if (arena.ready() && (!custom || hostRequested) && readyToPlay()) {
                    session.transition(countdown());
                }
            }
        };
    }

    private Phase countdown() {
        return new Phase() {
            @Override public String id() { return "countdown"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_STARTING; }

            @Override
            public void onEnter() {
                countdownTitle(settings.countdown());
            }

            @Override
            public void onTick(long ticks) {
                if (!readyToPlay()) {
                    cancelCountdown();
                } else if (ticks >= settings.countdown()) {
                    session.transition(playing(entrants()));
                } else if (ticks % 20 == 0) {
                    countdownTitle(settings.countdown() - ticks);
                }
            }
        };
    }

    private Phase playing(List<Player> roster) {
        return new Phase() {
            @Override public String id() { return "playing"; }
            @Override public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            @Override public void onEnter() { begin(roster); }
            @Override public void onTick(long ticks) { playTick(ticks); }

            @Override
            public void onExit() {
                combat.clear();
                pickups.clear();
                plugin.getServer().getOnlinePlayers().forEach(player -> items.remove(player, Kind.TRACKER));
            }
        };
    }

    private void countdownTitle(long remaining) {
        for (Player player : entrants()) {
            player.showTitle(Title.title(text.text(player, "countdown", number("seconds", Math.ceilDiv(remaining, 20))),
                Component.empty(), Title.Times.times(Duration.ZERO, Duration.ofMillis(850), Duration.ofMillis(150))));
            player.playSound(player, Sound.BLOCK_NOTE_BLOCK_PLING, 0.6f, 1.0f);
        }
    }

    boolean host(Player player) {
        return custom && (player.hasPermission("nexus.murdermystery.host")
            || api.context().ownerUuid().filter(owner -> owner.equalsIgnoreCase(player.getUniqueId().toString())).isPresent());
    }

    int hostStart(Player player) {
        if (!host(player) || session.state() != GameState.GAME_STATE_WAITING || api.status().drainRequested()) {
            text.tell(player, "host.unavailable");
            return 0;
        }
        if (entrants().size() < settings.minimum()) {
            text.tell(player, "host.minimum", number("count", settings.minimum()));
            return 0;
        }
        hostRequested = true;
        text.tell(player, "host.requested");
        return 1;
    }

    int hostCancel(Player player) {
        if (!host(player) || !(session.state() == GameState.GAME_STATE_STARTING
            || session.state() == GameState.GAME_STATE_WAITING && hostRequested)) {
            text.tell(player, "host.unavailable");
            return 0;
        }
        cancelCountdown();
        return 1;
    }

    private void cancelCountdown() {
        hostRequested = false;
        plugin.getServer().getOnlinePlayers().forEach(Player::clearTitle);
        broadcast("cancelled");
        session.transition(waiting());
    }

    private boolean readyToPlay() {
        return !api.status().drainRequested() && entrants().size() >= settings.minimum();
    }

    private List<Player> entrants() {
        return session.alive().stream().filter(p -> p.state() == State.ALIVE)
            .flatMap(p -> p.player().stream()).toList();
    }

    private void begin(List<Player> roster) {
        var ids = roster.stream().map(Player::getUniqueId).toList();
        round = new Round(settings.mode(), draft.deal(settings.mode(), ids), random);
        // Hidden roles and contracts are independent of the framework's public party teams.
        session.participants().forEach(p -> session.teams().leave(p.uuid()));
        var spawns = new ArrayList<>(arena.spawns());
        Collections.shuffle(spawns, random);
        for (int i = 0; i < roster.size(); i++) {
            Player player = roster.get(i);
            UUID id = player.getUniqueId();
            inputs.put(id, new Input());
            arm(player, spawns.get(i));
            session.stat(id, "games_played", 1);
            if (!settings.mode().mystery()) {
                session.stat(id, settings.mode().id + "_games_played", 1);
            }
            reveal(player);
            if (settings.mode() == Mode.ASSASSINS) {
                revealContract(player);
            }
        }
        plugin.getServer().getOnlinePlayers().stream().filter(player -> !round.alive(player.getUniqueId()))
            .forEach(player -> player.teleport(arena.entrance()));
        if (settings.mode().mystery()) {
            pickups.sites(arena.gold());
            for (int i = 0; i < settings.gold().initial(); i++) {
                pickups.spawnGold();
            }
        }
        broadcast("started");
        broadcast("fair-play");
    }

    private void reveal(Player player) {
        String role = key(role(player));
        player.showTitle(Title.title(text.text(player, "role." + role), text.text(player, "objective." + role), REVEAL));
        player.playSound(player, Sound.BLOCK_NOTE_BLOCK_CHIME, 0.65f, 0.9f);
    }

    private void revealContract(Player player) {
        String name = targetName(player);
        if (!name.isEmpty()) {
            text.tell(player, "contract", Placeholder.unparsed("target", name));
        }
    }

    private String targetName(Player player) {
        UUID target = round.target(player.getUniqueId());
        return target == null ? "" : session.participant(target).map(Participant::name).orElse("");
    }

    private void arm(Player player, Location spawn) {
        player.getInventory().clear();
        player.getInventory().setHeldItemSlot(0);
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        player.setGameMode(GameMode.ADVENTURE);
        player.setFoodLevel(20);
        player.setFallDistance(0);
        player.teleport(spawn);
        if (role(player).knife()) {
            give(player, Kind.KNIFE);
        }
        if (role(player) == Role.MURDERER) {
            give(player, Kind.SPRINT);
            give(player, Kind.DECOY);
        }
        if (bow(player) != Bow.NONE) {
            equipBow(player);
        }
    }

    private void equipBow(Player player) {
        give(player, Kind.BOW);
        give(player, Kind.ARROW);
    }

    private void give(Player player, Kind kind) {
        player.getInventory().setItem(kind.slot, items.make(kind, text.text(player, "item." + key(kind))));
    }

    Role role(Player player) { return round.role(player.getUniqueId()); }
    Bow bow(Player player) { return round.bow(player.getUniqueId()); }
    long ticks() { return session.phaseTicks(); }

    boolean playing() { return round != null && !finished && session.state() == GameState.GAME_STATE_IN_GAME; }

    boolean canFight(Player player) {
        UUID id = player.getUniqueId();
        return playing() && round.alive(id) && arena.contains(player.getWorld()) && !player.isDead()
            && !session.spectators().isSpectator(player) && ticks() >= inputs.get(id).protectedUntil;
    }

    void activity(Player player) {
        if (playing() && round.alive(player.getUniqueId())) {
            Input input = inputs.get(player.getUniqueId());
            input.lastActivity = ticks();
            input.warned = false;
        }
    }

    boolean cooldown(Player player, Kind kind, int duration) {
        var cooldowns = inputs.get(player.getUniqueId()).cooldowns;
        if (cooldowns.getOrDefault(kind, 0L) > ticks()) {
            return false;
        }
        cooldowns.put(kind, ticks() + duration);
        player.setCooldown(kind.material, duration);
        activity(player);
        return true;
    }

    void usedBow(Player player) {
        round.spentGoldBow(player.getUniqueId(), settings.gold().cost());
        if (bow(player) == Bow.NONE) {
            items.remove(player, Kind.BOW);
            items.remove(player, Kind.ARROW);
            return;
        }
        // Paper consumes the arrow before calling EntityShootBowEvent. Refill once the shot finishes.
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (canFight(player) && bow(player) != Bow.NONE) {
                give(player, Kind.ARROW);
            }
        });
    }

    private void playTick(long tick) {
        for (Player player : entrants()) {
            if (round.alive(player.getUniqueId()) && arena.belowFloor(player.getLocation())) {
                environment(player);
                if (finished) {
                    return;
                }
            }
        }
        if (checkResult()) {
            return;
        }
        combat.tick(tick);
        if (finished) {
            return;
        }
        if (settings.mode().mystery() && tick % settings.gold().interval() == 0) {
            pickups.spawnGold();
        }
        if (tick % 5 == 0 && settings.mode().mystery()) {
            entrants().stream().filter(this::canFight).forEach(this::collect);
        }
        if (tick % 20 == 0) {
            if (settings.mode().mystery()) {
                entrants().stream().filter(this::canFight).forEach(this::updateTrackers);
            }
            checkAfk(tick);
        }
        if (!finished && tick % settings.ambience() == 0) {
            entrants().forEach(player -> player.playSound(player, Sound.AMBIENT_CAVE, 0.35f, 0.95f));
        }
        if (!finished && tick % settings.reminders() == 0) {
            broadcast("fair-play");
        }
    }

    private void collect(Player player) {
        pickups.collect(player.getLocation(), type -> switch (type) {
            case GOLD -> collectGold(player);
            case BOW -> claimBow(player);
        });
    }

    private boolean collectGold(Player player) {
        Bow before = bow(player);
        UUID id = player.getUniqueId();
        if (!round.takeGold(id, settings.gold().cost())) {
            return false;
        }
        session.stat(id, "gold_collected", 1);
        player.playSound(player, Sound.ENTITY_EXPERIENCE_ORB_PICKUP, 0.55f, 1.3f);
        if (before != bow(player)) {
            equipBow(player);
            text.hint(player, "gold-bow");
        } else {
            text.hint(player, "gold-pickup", number("collected", round.gold(id)), number("cost", settings.gold().cost()));
        }
        return true;
    }

    private boolean claimBow(Player player) {
        if (!round.claimDetectiveBow(player.getUniqueId())) {
            return false;
        }
        equipBow(player);
        items.remove(player, Kind.TRACKER);
        text.tell(player, "detective-recovered");
        player.playSound(player, Sound.BLOCK_NOTE_BLOCK_CHIME, 0.75f, 1.2f);
        return true;
    }

    private void updateTrackers(Player player) {
        Location nearest = role(player).law() && bow(player) != Bow.DETECTIVE
            ? pickups.nearestBow(player.getLocation()) : null;
        if (nearest == null) {
            items.remove(player, Kind.TRACKER);
        } else {
            player.setCompassTarget(nearest);
            if (!items.is(player.getInventory().getItem(Kind.TRACKER.slot), Kind.TRACKER)) {
                give(player, Kind.TRACKER);
                text.hint(player, "detective-hint");
            }
        }
    }

    private void checkAfk(long tick) {
        var losses = new ArrayList<Player>();
        for (Player player : entrants()) {
            UUID id = player.getUniqueId();
            if (!round.alive(id)) {
                continue;
            }
            Input input = inputs.get(id);
            long idle = tick - input.lastActivity;
            if (idle >= settings.afk()) {
                losses.add(player);
            } else if (!input.warned && idle > 0 && idle >= settings.afk() - settings.afkWarning()) {
                input.warned = true;
                text.tell(player, "afk-warning", number("seconds", Math.ceilDiv(settings.afk() - idle, 20)));
                player.playSound(player, Sound.BLOCK_NOTE_BLOCK_BASS, 0.7f, 0.7f);
            }
        }
        for (Player player : losses) {
            text.tell(player, "afk");
            applyLoss(round.forfeit(player.getUniqueId()), player, null, EliminationCause.DISQUALIFIED, false);
        }
        if (!losses.isEmpty() && !checkResult() && settings.mode() == Mode.ASSASSINS) {
            entrants().forEach(this::revealContract);
        }
    }

    void strike(Player attacker, Player victim, Weapon weapon) {
        if (!canFight(attacker) || !canFight(victim)) {
            return;
        }
        activity(attacker);
        UUID newContract = round.hunter(victim.getUniqueId());
        var strike = round.hit(attacker.getUniqueId(), victim.getUniqueId(), weapon);
        if (strike.losses().isEmpty()) {
            return;
        }
        if (strike.killer() != null) {
            countKill(attacker, weapon);
        }
        if (strike.penalty()) {
            text.tell(attacker, "friendly-fire");
        }
        for (Loss loss : strike.losses()) {
            Player lost = loss.player().equals(victim.getUniqueId()) ? victim : attacker;
            applyLoss(loss, lost, strike.killer() == null ? null : attacker, EliminationCause.KILLED, true);
        }
        if (!checkResult() && settings.mode() == Mode.ASSASSINS) {
            // The new target of the victim's former hunter is the only changed contract.
            if (newContract != null) {
                session.participant(newContract).flatMap(Participant::player).ifPresent(this::revealContract);
            } else {
                entrants().forEach(this::revealContract);
            }
        }
    }

    private void countKill(Player killer, Weapon weapon) {
        UUID id = killer.getUniqueId();
        session.stat(id, "kills", 1);
        if (weapon == Weapon.BOW) {
            session.stat(id, "bow_kills", 1);
        }
        switch (role(killer)) {
            case MURDERER -> session.stat(id, "kills_as_murderer", 1);
            case INFECTED -> {
                session.stat(id, "infection_kills", 1);
                session.stat(id, "infection_conversions", 1);
            }
            case SURVIVOR -> {
                session.stat(id, "infection_kills", 1);
                session.stat(id, "infection_bow_kills", 1);
            }
            case ASSASSIN -> session.stat(id, "assassins_kills", 1);
            default -> { }
        }
    }

    private void applyLoss(Loss loss, Player player, Player killer, EliminationCause cause, boolean physical) {
        Location at = player.getLocation();
        if (loss.dropBow()) {
            Location drop = arena.contains(at.getWorld()) ? at.clone() : arena.entrance();
            drop.setY(arena.entrance().getY());
            pickups.dropBow(drop, items.make(Kind.BOW, text.text(player, "item.bow")));
            broadcast("detective-dropped");
        }
        if (physical) {
            var cosmetics = api.cosmetics();
            if (arena.contains(at.getWorld()) && !arena.belowFloor(at)) {
                props.corpse(player, at);
                at.getWorld().playSound(at, Sound.ENTITY_PLAYER_DEATH, 0.65f, 1.0f);
            }
            if (killer != null) {
                cosmetics.kill(killer, player, at, loss.type() == LossType.ELIMINATED);
            }
            cosmetics.death(player, at);
        }
        combat.removePlayer(player);
        switch (settings.mode()) {
            case INFECTION -> session.stat(loss.player(), "infection_deaths", 1);
            case ASSASSINS -> session.stat(loss.player(), "assassins_deaths", 1);
            default -> { }
        }
        if (loss.type() == LossType.ELIMINATED) {
            player.getInventory().clear();
            session.participant(loss.player()).ifPresent(p -> session.eliminate(p, cause));
        } else {
            session.stat(loss.player(), "deaths", 1);
            if (loss.type() == LossType.CONVERTED) {
                session.stat(loss.player(), "infection_times_converted", 1);
            }
            returnInfected(player);
        }
    }

    private void returnInfected(Player player) {
        UUID id = player.getUniqueId();
        var survivors = entrants().stream().filter(other -> round.alive(other.getUniqueId()) && role(other) == Role.SURVIVOR)
            .filter(other -> arena.contains(other.getWorld())).map(Player::getLocation).toList();
        Location spawn = arena.spawns().stream()
            .max(java.util.Comparator.comparingDouble(point -> survivors.stream()
                .mapToDouble(point::distanceSquared).min().orElse(0))).orElseGet(arena::entrance);
        inputs.get(id).protectedUntil = ticks() + settings.infection().spawnProtection();
        activity(player);
        if (player.isDead()) {
            respawns.put(id, spawn);
        } else {
            arm(player, spawn);
            reveal(player);
        }
    }

    void environment(Player player) {
        if (playing() && round.alive(player.getUniqueId())) {
            applyLoss(round.environment(player.getUniqueId()), player, null, EliminationCause.ENVIRONMENT, true);
            if (!checkResult() && settings.mode() == Mode.ASSASSINS) {
                entrants().forEach(this::revealContract);
            }
        }
    }

    Location respawn(Player player) {
        if (round == null) {
            return lobby;
        }
        Location spawn = respawns.remove(player.getUniqueId());
        if (spawn != null && playing()) {
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (player.isOnline() && playing() && round.alive(player.getUniqueId())) {
                    arm(player, spawn);
                    reveal(player);
                }
            });
            return spawn;
        }
        return arena.entrance();
    }

    private boolean checkResult() {
        if (finished) {
            return true;
        }
        var result = round.outcome(ticks(), settings.limit(), settings.infection().lastSurvivor());
        if (result == null) {
            return false;
        }
        finished = true;
        var winners = result.winners().stream().flatMap(id -> session.participant(id).stream()).toList();
        for (Participant participant : winners) {
            UUID id = participant.uuid();
            switch (round.originalRole(id)) {
                case MURDERER, DETECTIVE, INNOCENT -> session.stat(id, "wins_as_" + key(round.originalRole(id)), 1);
                case SURVIVOR, INFECTED -> {
                    session.stat(id, "infection_wins", 1);
                    session.stat(id, "infection_wins_as_" + key(round.role(id)), 1);
                }
                case ASSASSIN -> session.stat(id, "assassins_wins", 1);
            }
        }
        broadcast("victory." + key(result.victory()));
        int celebration = GameSettings.of(session).integer("game.recycle-seconds", 15, 0, 3600);
        api.cosmetics().victory(winners.stream().flatMap(p -> p.player().stream()).toList(), Duration.ofSeconds(celebration));
        session.end(winners);
        return true;
    }

    void join(Player player) {
        if (round == null) {
            if (!session.spectators().isSpectator(player)) {
                player.setGameMode(GameMode.ADVENTURE);
                player.getInventory().clear();
                if (!lobby.getWorld().equals(player.getWorld())) {
                    player.teleport(lobby);
                }
            }
        } else if (!round.alive(player.getUniqueId())) {
            session.participant(player.getUniqueId()).filter(p -> p.state() == State.ALIVE)
                .ifPresent(p -> session.eliminate(p, EliminationCause.DISCONNECTED));
            player.teleport(arena.entrance());
        }
        api.sidebars().show(player, viewer -> text.text(viewer, "sidebar.title"), this::sidebar, 10);
    }

    void quit(Player player) {
        if (playing() && round.alive(player.getUniqueId())) {
            applyLoss(round.forfeit(player.getUniqueId()), player, null, EliminationCause.DISCONNECTED, false);
            // Let the framework remove the disconnecting player before awarding or celebrating.
            plugin.getServer().getScheduler().runTask(plugin, () -> {
                if (playing() && !checkResult() && settings.mode() == Mode.ASSASSINS) {
                    entrants().forEach(this::revealContract);
                }
            });
        }
        api.sidebars().hide(player);
    }

    private List<Component> sidebar(Player viewer) {
        var lines = new ArrayList<Component>();
        lines.add(text.text(viewer, "mode." + settings.mode().id));
        if (finished || session.state() == GameState.GAME_STATE_ENDING) {
            lines.add(text.text(viewer, "sidebar.ending"));
            return lines;
        }
        if (round == null) {
            lines.add(text.text(viewer, "sidebar.waiting-players", number("count", entrants().size()),
                number("minimum", settings.minimum())));
            if (session.state() == GameState.GAME_STATE_STARTING) {
                lines.add(text.text(viewer, "countdown", number("seconds", Math.ceilDiv(settings.countdown() - ticks(), 20))));
            } else if (!arena.ready()) {
                lines.add(text.text(viewer, "sidebar.building"));
            } else if (custom && !hostRequested) {
                lines.add(text.text(viewer, "sidebar.host"));
            }
            return lines;
        }
        boolean alive = round.alive(viewer.getUniqueId());
        var label = text.text(viewer, alive ? "role." + key(role(viewer)) : "role.spectator");
        lines.add(text.text(viewer, "sidebar.role", Placeholder.component("role", label)));
        long remaining = Math.max(0, settings.limit() - ticks());
        lines.add(text.text(viewer, "sidebar.time", number("seconds", Math.ceilDiv(remaining, 20))));
        switch (settings.mode()) {
            case CLASSIC, DOUBLE_UP -> {
                lines.add(text.text(viewer, "sidebar.innocents", number("count", round.count(Role.INNOCENT))));
                lines.add(text.text(viewer, "sidebar.detective", number("armed", round.armedDetectives()),
                    number("dropped", pickups.bowCount())));
                if (alive && role(viewer) == Role.INNOCENT && bow(viewer) != Bow.DETECTIVE) {
                    lines.add(text.text(viewer, "sidebar.gold", number("collected", round.gold(viewer.getUniqueId())),
                        number("cost", settings.gold().cost())));
                }
            }
            case INFECTION -> {
                lines.add(text.text(viewer, "sidebar.survivors", number("count", round.count(Role.SURVIVOR))));
                long deadline = round.survivorDeadline(settings.infection().lastSurvivor());
                if (deadline != Long.MAX_VALUE) {
                    lines.add(text.text(viewer, "sidebar.last-survivor",
                        number("seconds", Math.ceilDiv(Math.max(0, Math.min(settings.limit(), deadline) - ticks()), 20))));
                }
            }
            case ASSASSINS -> {
                lines.add(text.text(viewer, "sidebar.assassins", number("count", round.living())));
                if (alive) {
                    lines.add(text.text(viewer, "contract", Placeholder.unparsed("target", targetName(viewer))));
                }
            }
        }
        return lines;
    }

    private void broadcast(String key, TagResolver... tags) {
        plugin.getServer().getOnlinePlayers().forEach(player -> text.tell(player, key, tags));
    }

    void dispose() {
        combat.clear();
        pickups.clear();
        props.clearCorpses();
        plugin.getServer().getOnlinePlayers().forEach(api.sidebars()::hide);
        arena.dispose(lobby);
    }
}
