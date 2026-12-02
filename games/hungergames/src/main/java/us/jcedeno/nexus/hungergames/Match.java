package us.jcedeno.nexus.hungergames;

import io.papermc.paper.command.brigadier.CommandSourceStack;
import java.time.Duration;
import java.util.*;
import java.util.logging.Level;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.*;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

final class Match {
    enum Stage {
        WAITING(GameState.GAME_STATE_WAITING), COUNTDOWN(GameState.GAME_STATE_STARTING),
        PEDESTALS, GRACE, HUNT, DEATHMATCH;
        final GameState state;
        Stage() { this(GameState.GAME_STATE_IN_GAME); }
        Stage(GameState state) { this.state = state; }
        String id() { return name().toLowerCase(Locale.ROOT); }
    }

    final JavaPlugin plugin;
    final GameSession session;
    final NexusApi api;
    final Rules rules;
    final LootCatalog loot;
    final Arena arena;
    final MatchClock clock;
    final MatchEvents events;
    final Sponsors sponsors;
    final SupplyDrops drops;
    final QueuedParties parties = new QueuedParties();
    final Map<UUID, Integer> seats = new HashMap<>();
    private final Set<UUID> relocate = new HashSet<>();
    private final Set<UUID> equipped = new HashSet<>();
    private final Set<UUID> finaleKits = new HashSet<>();
    private Location lobby;
    Stage stage;
    boolean ready;
    boolean feastOpen;
    int lootGeneration;

    Match(JavaPlugin plugin, GameSession session, NexusApi api, Rules rules, LootCatalog loot) {
        this.plugin = plugin;
        this.session = session;
        this.api = api;
        this.rules = rules;
        this.loot = loot;
        if (!Set.of("solo", "duos", "modern").contains(session.mode())) throw new IllegalArgumentException("Unsupported Hunger Games game.mode: " + session.mode());
        if (rules.minimum() <= session.teams().teamSize())
            throw new IllegalArgumentException("min-players must allow at least two competing teams");
        arena = new Arena(rules);
        clock = new MatchClock(rules.refill());
        lobby = Bukkit.getWorlds().getFirst().getSpawnLocation();
        sponsors = new Sponsors(this);
        drops = new SupplyDrops(this);
        events = new MatchEvents(this);
    }

    Phase phase(Stage next) {
        return new Phase() {
            public String id() { return next.id(); }
            public GameState gameState() { return next.state; }
            public void onEnter() { stage = next; enter(); }
            public void onTick(long ticks) { tick(ticks); }
        };
    }

    private void go(Stage next) { session.transition(phase(next)); }

    void assigned(Arrival arrival) {
        if (stage == Stage.WAITING || stage == Stage.COUNTDOWN) parties.arrive(arrival);
    }

    boolean running() { return session.state() == GameState.GAME_STATE_IN_GAME; }
    boolean playing() { return running() && stage != Stage.PEDESTALS; }
    boolean alive(Player p) {
        return session.participant(p.getUniqueId()).map(entry -> entry.state() == Participant.State.ALIVE).orElse(false);
    }

    private void enter() {
        switch (stage) {
            case WAITING -> { }
            case COUNTDOWN -> announce("countdown", tag("time", rules.countdown()));
            case PEDESTALS -> {
                List<Participant> entrants = new ArrayList<>(session.alive());
                Collections.shuffle(entrants, new Random(rules.seed()));
                for (var p : entrants) {
                    seats.put(p.uuid(), seats.size());
                    relocate.add(p.uuid());
                    p.player().ifPresent(this::admit);
                }
                for (Player p : Bukkit.getOnlinePlayers())
                    if (session.spectators().isSpectator(p)) p.teleport(arena.gallery());
                announce(rules.explosive() ? "pedestals-explode" : "pedestals", tag("time", rules.freeze()));
            }
            case GRACE -> announce("grace", tag("time", rules.grace()));
            case HUNT -> {
                if (rules.modern() != null) {
                    var border = arena.world.getWorldBorder();
                    border.setDamageBuffer(0);
                    border.changeSize(arena.plan.ring * 2 + 8, 20L * rules.modern().huntShrinkSeconds());
                    announce("hunt-border", tag("time", rules.modern().huntShrinkSeconds()));
                }
                announce("hunt");
            }
            case DEATHMATCH -> {
                drops.close();
                double diameter = 2 * arena.plan.ring + 8;
                var border = arena.world.getWorldBorder();
                border.setSize(diameter);
                border.setDamageBuffer(0);
                border.changeSize(rules.diameter(), rules.shrink() * 20L);
                for (var p : session.alive()) {
                    relocate.add(p.uuid());
                    p.player().ifPresent(this::toSeat);
                }
                Bukkit.getOnlinePlayers().forEach(Player::closeInventory);
                announce("deathmatch", tag("time", rules.shrink()));
            }
        }
    }

    void admit(Player p) {
        if (!running()) {
            p.getInventory().clear();
            p.setGameMode(GameMode.ADVENTURE);
            p.teleport(lobby);
        } else if (seats.containsKey(p.getUniqueId())) {
            if (equipped.add(p.getUniqueId())) {
                p.getInventory().clear();
                p.getActivePotionEffects().forEach(effect -> p.removePotionEffect(effect.getType()));
                p.setHealth(Objects.requireNonNull(p.getAttribute(Attribute.MAX_HEALTH)).getValue());
                p.setFoodLevel(20);
                p.setSaturation(5);
                p.setFireTicks(0);
                p.setFreezeTicks(0);
                p.setFallDistance(0);
                p.setGameMode(GameMode.ADVENTURE);
                var compass = ItemStack.of(Material.COMPASS);
                compass.editMeta(meta -> meta.displayName(text(p, "tracker")));
                p.getInventory().setItem(8, compass);
            }
            if (relocate.contains(p.getUniqueId()) || p.getWorld() != arena.world) toSeat(p);
        }
    }

    private void toSeat(Player p) {
        var destination = arena.seat(seats.get(p.getUniqueId()));
        if (stage == Stage.DEATHMATCH && !arena.world.getWorldBorder().isInside(destination))
            destination = arena.world.getSpawnLocation();
        if (p.teleport(destination)) {
            if (stage == Stage.DEATHMATCH && rules.modern() != null && rules.modern().finaleMace()
                    && finaleKits.add(p.getUniqueId())) {
                var mace = ItemStack.of(Material.MACE);
                var previous = p.getInventory().getItem(0);
                p.getInventory().setItem(0, mace);
                if (previous != null && !previous.isEmpty()) {
                    p.getInventory().addItem(previous).values().forEach(item ->
                        arena.world.dropItemNaturally(p.getLocation(), item));
                }
            }
            relocate.remove(p.getUniqueId());
            p.setFallDistance(0);
        }
    }

    private long onlineEntrants() {
        return session.alive().stream().filter(p -> p.state() == Participant.State.ALIVE && p.player().isPresent()).count();
    }

    private boolean enough() { return onlineEntrants() >= rules.minimum() && !api.status().drainRequested(); }
    private boolean custom() { return api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME; }

    private void tick(long ticks) {
        if (stage == Stage.WAITING && !ready) {
            try {
                if (arena.world == null) arena.open(rules.seed());
                ready = arena.warm(plugin);
            } catch (RuntimeException failed) {
                plugin.getLogger().log(Level.SEVERE, "Cannot prepare Hunger Games arena. Recycling instance.", failed);
                session.transition(new Phase() {
                    public String id() { return "ending"; }
                    public GameState gameState() { return GameState.GAME_STATE_ENDING; }
                });
                session.recycle(Duration.ZERO);
                return;
            }
            if (ready) {
                plugin.getLogger().info("Hunger Games arena ready");
                lobby = arena.gallery();
                Bukkit.getOnlinePlayers().forEach(p -> p.teleport(lobby));
            }
        }
        if (stage == Stage.HUNT) drops.tick(ticks);
        if (ticks % 20 != 0) return;
        int seconds = Math.toIntExact(ticks / 20);
        switch (stage) {
            case WAITING -> {
                if (ready && enough() && !custom()) go(Stage.COUNTDOWN);
            }
            case COUNTDOWN -> {
                if (!enough()) {
                    announce("cancelled");
                    go(Stage.WAITING);
                } else if (seconds >= rules.countdown()) {
                    parties.assign(session.teams(), session.alive().stream().map(Participant::uuid).toList());
                    go(Stage.PEDESTALS);
                }
                else countdown(rules.countdown() - seconds);
            }
            case PEDESTALS -> {
                if (finishIfDecided()) return;
                if (seconds >= rules.freeze()) go(Stage.GRACE);
                else countdown(rules.freeze() - seconds);
            }
            case GRACE, HUNT, DEATHMATCH -> {
                if (finishIfDecided()) return;
                clock.advance();
                for (Player p : Bukkit.getOnlinePlayers()) {
                    if (alive(p)) track(p);
                    else sponsors.watch(p);
                }
                if (stage == Stage.DEATHMATCH) {
                    if (seconds >= rules.shrink() + rules.finale()) finish(List.of());
                    return;
                }
                if (clock.refillDue()) {
                    lootGeneration = clock.generation();
                    events.closeChestViews();
                    announce("refill");
                }
                if (clock.elapsed() == Math.max(1, rules.feast() - rules.warning()))
                    feastNotice("feast-warning");
                if (clock.elapsed() == rules.feast()) {
                    feastOpen = true;
                    feastNotice("feast");
                }
                if (stage == Stage.GRACE && seconds >= rules.grace()) go(Stage.HUNT);
                if (stage == Stage.HUNT && clock.deathmatchDue(session.alive().size(), rules.threshold(), rules.deadline()))
                    go(Stage.DEATHMATCH);
            }
        }
    }

    private void feastNotice(String key) {
        announce(key, tag("x", arena.plan.feast.x()), tag("z", arena.plan.feast.z()),
            tag("time", rules.feast() - clock.elapsed()));
    }

    private void countdown(int left) {
        if (left <= 5 || left % 10 == 0) {
            for (Player p : Bukkit.getOnlinePlayers()) {
                p.sendActionBar(text(p, "seconds", tag("time", left)));
                p.playSound(p, Sound.BLOCK_NOTE_BLOCK_PLING, 0.5f, 1f);
            }
        }
    }

    private boolean finishIfDecided() {
        var living = session.alive();
        if (living.isEmpty()) {
            finish(List.of());
            return true;
        }
        Participant survivor = living.iterator().next();
        var members = survivor.team().map(Team::members).orElse(Set.of(survivor.uuid()));
        if (!living.stream().allMatch(p -> members.contains(p.uuid()))) return false;
        finish(session.participants().stream().filter(p -> members.contains(p.uuid())).toList());
        return true;
    }

    private void finish(List<Participant> winners) {
        var winningIds = winners.stream().map(Participant::uuid).collect(java.util.stream.Collectors.toSet());
        for (UUID player : seats.keySet()) {
            session.stat(player, "games_played", 1);
            if (!winningIds.isEmpty() && !winningIds.contains(player)) session.stat(player, "losses", 1);
        }
        session.end(winners);
    }

    void recycle() {
        drops.close();
        session.recycle(Duration.ofSeconds(rules.recycle()));
    }

    private void track(Player viewer) {
        // Only a held compass is visible. Avoid scanning every inventory and creating item meta each tick.
        var inv = viewer.getInventory();
        for (var hand : List.of(EquipmentSlot.HAND, EquipmentSlot.OFF_HAND)) {
            var item = inv.getItem(hand);
            if (item == null || item.getType() != Material.COMPASS) continue;
            var team = session.teams().teamOf(viewer.getUniqueId());
            var nearest = session.alive().stream().filter(p -> !p.uuid().equals(viewer.getUniqueId()) &&
                    team.map(t -> !t.members().contains(p.uuid())).orElse(true))
                .flatMap(p -> p.player().stream()).filter(p -> p.getWorld() == viewer.getWorld())
                .min(Comparator.comparingDouble(p -> p.getLocation().distanceSquared(viewer.getLocation())));
            item.editMeta(CompassMeta.class, meta -> {
                meta.setLodestoneTracked(false);
                meta.setLodestone(nearest.map(Player::getLocation).orElse(null));
            });
            inv.setItem(hand, item);
        }
    }

    void command(CommandSourceStack source, String[] args) {
        var sender = source.getSender();
        if (!(sender instanceof Player p)) {
            sender.sendMessage(text(sender, "players-only"));
            return;
        }
        String action = args.length == 1 ? args[0].toLowerCase(Locale.ROOT) : "";
        if (action.equals("sponsor")) {
            sponsors.open(p);
        } else if (Set.of("start", "cancel").contains(action)) {
            boolean host = api.context().ownerUuid().map(id -> id.equalsIgnoreCase(p.getUniqueId().toString())).orElse(false)
                || p.hasPermission("nexus.hungergames.host");
            if (!custom() || !host) p.sendMessage(text(p, "host-only"));
            else if (action.equals("start") && stage == Stage.WAITING && ready && enough()) go(Stage.COUNTDOWN);
            else if (action.equals("cancel") && stage == Stage.COUNTDOWN) {
                announce("cancelled");
                go(Stage.WAITING);
            } else p.sendMessage(text(p, "unavailable", tag("min", rules.minimum())));
        } else p.sendMessage(text(p, "help"));
    }

    void sidebar(Player p) {
        api.sidebars().show(p, viewer -> text(viewer, "title"), viewer -> {
            var state = session.currentPhase().id();
            int elapsed = (int)(session.phaseTicks() / 20);
            int left = switch (state) {
                case "countdown" -> rules.countdown() - elapsed;
                case "pedestals" -> rules.freeze() - elapsed;
                case "grace" -> rules.grace() - elapsed;
                case "hunt" -> rules.deadline() - clock.elapsed();
                case "deathmatch" -> rules.shrink() + rules.finale() - elapsed;
                default -> -1;
            };
            int kills = session.participant(viewer.getUniqueId()).map(Participant::kills).orElse(0);
            var lines = new ArrayList<Component>();
            lines.add(text(viewer, "phase." + state));
            if (left >= 0) lines.add(text(viewer, "time", tag("value", format(left))));
            if (stage == Stage.WAITING) {
                if (!ready) lines.add(text(viewer, "preparing"));
                else if (custom()) lines.add(text(viewer, "await-host"));
                lines.add(text(viewer, "minimum", tag("value", rules.minimum())));
            }
            if (playing() && session.spectators().isSpectator(viewer))
                lines.add(text(viewer, "credit", tag("value", sponsors.balance(viewer))));
            lines.add(text(viewer, "alive", tag("value", session.alive().size())));
            lines.add(text(viewer, "kills", tag("value", kills)));
            if (playing() && stage != Stage.DEATHMATCH) lines.add(text(viewer, "next-refill", tag("value", format(clock.untilRefill()))));
            session.teams().teamOf(viewer.getUniqueId()).filter(team -> session.teams().teamSize() > 1)
                .ifPresent(team -> lines.add(text(viewer, "team", tag("value", team.name()))));
            return lines;
        }, 20);
    }

    private static String format(int seconds) { return "%d:%02d".formatted(seconds / 60, seconds % 60); }
    static TagResolver tag(String key, Object value) { return Placeholder.unparsed(key, String.valueOf(value)); }
    Component text(Audience viewer, String key, TagResolver... args) {
        return api.messages().translate(viewer, "hg." + key, args);
    }
    void announce(String key, TagResolver... args) {
        for (Player p : Bukkit.getOnlinePlayers()) p.sendMessage(text(p, key, args));
    }
}
