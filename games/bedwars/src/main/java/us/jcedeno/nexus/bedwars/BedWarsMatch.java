package us.jcedeno.nexus.bedwars;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;
import static us.jcedeno.nexus.bedwars.ShopCatalog.*;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Level;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Sound;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.DragonFireball;
import org.bukkit.entity.Player;
import org.bukkit.entity.Villager;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.participant.Participant.State;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** Coordinates match phases, team lives and outcomes on the server thread. */
final class BedWarsMatch {
    private static final String KEY = "NexusBedWars:bedwars.";

    final JavaPlugin plugin;
    final NexusApi api;
    final GameSession session;
    final BedWarsSettings settings;
    final BedWarsArena arena;
    final BedWarsGear gear;
    final BedWarsShops shops;
    final BedWarsSupplies supplies;
    final BedWarsUtility utility;
    final Location lobby;

    private final int recycleSeconds;
    private final boolean custom;
    private final Map<UUID, BedWarsLife> lives = new HashMap<>();
    private final Map<UUID, BedWarsTeam> assignments = new HashMap<>();
    private final Map<ArenaPlan.Point, BedWarsTeam> beds = new HashMap<>();
    private final Map<Villager, Shopkeeper> villagers = new LinkedHashMap<>();
    private final Map<EnderDragon, BedWarsTeam> dragons = new LinkedHashMap<>();
    private volatile Map<UUID, ArenaPlan.Colour> chatColours = Map.of();
    private List<BedWarsTeam> teams = List.of();
    private long countdownEnd;
    private boolean hostRequested;

    record Shopkeeper(BedWarsTeam team, boolean upgrades) {}

    BedWarsMatch(JavaPlugin plugin, NexusApi api, GameSession session, BedWarsSettings settings, ShopCatalog catalog) {
        this.plugin = plugin;
        this.api = api;
        this.session = session;
        this.settings = settings;
        lobby = Bukkit.getWorlds().getFirst().getSpawnLocation();
        recycleSeconds = GameSettings.of(session).integer("game.recycle-seconds", 15, 0, 3600);
        custom = api.context().kind() == ServerKind.SERVER_KIND_CUSTOM_GAME;
        arena = new BedWarsArena(plugin, settings);
        gear = new BedWarsGear(plugin, catalog);
        shops = new BedWarsShops(this, catalog);
        shops.bind(plugin.getServer().getServicesManager().load(PaperPreferences.class));
        supplies = new BedWarsSupplies(plugin, this);
        utility = new BedWarsUtility(this);
        session.teams().friendlyFire(false);
        api.status().metadata("map", settings.mode().eggWars() ? "Opal Roost" : "Atoll");
        api.status().metadata("mutator", settings.mutator().id());
    }

    Phase waiting() {
        return new Phase() {
            public String id() { return "waiting"; }
            public GameState gameState() { return GameState.GAME_STATE_WAITING; }
            public void onTick(long ticks) { waitForPlayers(); }
        };
    }

    private void waitForPlayers() {
        try {
            arena.buildTick();
        } catch (RuntimeException error) {
            plugin.getLogger().log(Level.SEVERE, "Could not build Bed Wars arena", error);
            broadcast("arena-failed");
            session.end(List.of());
            return;
        }
        if (arena.ready() && canStart() && (!custom || hostRequested)) session.transition(countdown());
    }

    private Phase countdown() {
        return new Phase() {
            public String id() { return "countdown"; }
            public GameState gameState() { return GameState.GAME_STATE_STARTING; }
            public void onEnter() { countdownEnd = settings.countdown() * 20L; }
            public void onTick(long ticks) {
                if (!canStart()) cancel();
                else if (ticks >= countdownEnd) session.transition(battle());
                else if (ticks == 1 || ticks % 20 == 0) countDown(ticks);
            }
        };
    }

    private void countDown(long ticks) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.showTitle(Title.title(text(player, "countdown", number("seconds", Math.ceilDiv(countdownEnd - ticks, 20))),
                mutator(player), Title.Times.times(Duration.ZERO, Duration.ofMillis(850), Duration.ofMillis(150))));
        }
    }

    private boolean canStart() {
        return session.tournamentReady() && !api.status().drainRequested()
            && session.alive().stream().filter(p -> p.state() == State.ALIVE).count() >= settings.minimum();
    }

    private void cancel() {
        hostRequested = false;
        Bukkit.getOnlinePlayers().forEach(Player::clearTitle);
        broadcast("countdown-cancelled");
        session.transition(waiting());
    }

    boolean host(Player player) {
        return custom && (player.hasPermission("nexus.bedwars.host") || api.context().ownerUuid()
            .filter(owner -> owner.equalsIgnoreCase(player.getUniqueId().toString())).isPresent());
    }

    int hostStart(Player player) {
        if (!host(player) || session.state() != GameState.GAME_STATE_WAITING || api.status().drainRequested()) {
            tell(player, "host.unavailable");
            return 0;
        }
        if (!canStart()) {
            tell(player, "host.minimum", number("count", settings.minimum()));
            return 0;
        }
        hostRequested = true;
        tell(player, "host.requested");
        return 1;
    }

    int hostCancel(Player player) {
        if (!host(player) || (!hostRequested && session.state() != GameState.GAME_STATE_STARTING) || playing()) {
            tell(player, "host.unavailable");
            return 0;
        }
        cancel();
        return 1;
    }

    private Phase battle() {
        return new Phase() {
            public String id() { return "battle"; }
            public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            public void onEnter() { start(); }
            public void onTick(long ticks) { play(ticks); }
            public void onExit() { closeEntities(); }
        };
    }

    private void start() {
        hostRequested = false;
        var groups = new ArrayList<>(session.teams().teams());
        groups.removeIf(group -> group.members().isEmpty());
        var bases = arena.plan().bases;
        // Fours may have too many three-player premades to fit without moving some members.
        for (int index = bases.size(); index < groups.size(); index++) {
            for (var member : groups.get(index).members()) {
                var available = groups.subList(0, bases.size()).stream()
                    .filter(group -> group.members().size() < settings.mode().size).findFirst().orElseThrow();
                session.teams().join(available, member);
            }
        }
        var active = new ArrayList<BedWarsTeam>();
        var colours = new HashMap<UUID, ArenaPlan.Colour>();
        for (int index = 0; index < Math.min(groups.size(), bases.size()); index++) {
            var team = new BedWarsTeam(bases.get(index), groups.get(index));
            active.add(team);
            arena.bed(team.base, true);
            beds.put(team.base.bed(), team);
            if (!settings.mode().eggWars()) beds.put(team.base.bed().shift(team.base.inward(), 1), team);
            team.roster.members().forEach(id -> {
                assignments.put(id, team);
                colours.put(id, team.base.colour());
                lives.put(id, new BedWarsLife());
                session.stat(id, "games_played", 1);
                for (String key : List.of("wins", "kills", "deaths")) session.stat(id, key, 0);
            });
            spawnShop(team, false);
            spawnShop(team, true);
        }
        teams = List.copyOf(active);
        chatColours = Map.copyOf(colours);
        supplies.start();
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.clearTitle();
            joined(player, true);
        }
        broadcast(settings.mode().eggWars() ? "eggwars.started" : "started");
    }

    private void spawnShop(BedWarsTeam team, boolean upgrades) {
        var point = upgrades ? team.base.upgrades() : team.base.shop();
        var where = arena.at(point);
        where.setDirection(arena.at(team.base.center()).toVector().subtract(where.toVector()));
        var villager = arena.world().spawn(where, Villager.class, npc -> {
            npc.setAI(false);
            npc.setCollidable(false);
            npc.setInvulnerable(true);
            npc.setPersistent(false);
            npc.setSilent(true);
            npc.setProfession(upgrades ? Villager.Profession.ARMORER : Villager.Profession.MASON);
            npc.customName(text(null, upgrades ? "upgrades.title" : "shop.title"));
            npc.setCustomNameVisible(true);
        });
        villagers.put(villager, new Shopkeeper(team, upgrades));
    }

    Shopkeeper shopkeeper(org.bukkit.entity.Entity entity) { return villagers.get(entity); }

    boolean nearShop(Player player, BedWarsTeam team, boolean upgrades) {
        if (!fighter(player) || team != team(player)) return false;
        var location = arena.at(upgrades ? team.base.upgrades() : team.base.shop());
        return location.distanceSquared(player.getLocation()) <= 36;
    }

    int shopCommand(Player player, boolean upgrades) {
        var team = team(player);
        if (team == null || !nearShop(player, team, upgrades)) {
            tell(player, "shop.near");
            return 0;
        }
        shops.open(player, upgrades);
        return 1;
    }

    boolean playing() { return session.state() == GameState.GAME_STATE_IN_GAME; }
    long time() { return session.phaseTicks(); }
    List<BedWarsTeam> teams() { return teams; }
    BedWarsTeam team(Player player) { return assignments.get(player.getUniqueId()); }
    BedWarsLife life(Player player) { return lives.get(player.getUniqueId()); }
    ArenaPlan.Colour chatColour(UUID player) { return chatColours.get(player); }

    boolean fighter(Player player) {
        var life = life(player);
        return playing() && arena.contains(player.getWorld()) && life != null && !life.dead()
            && session.participant(player.getUniqueId()).filter(p -> p.state() == State.ALIVE).isPresent()
            && player.getGameMode() == GameMode.SURVIVAL;
    }

    void joined(Player player, boolean starting) {
        api.sidebars().show(player, viewer -> text(viewer, settings.mode().eggWars() ? "eggwars.title" : "title"), this::sidebar, 20);
        var team = team(player);
        var member = session.participant(player.getUniqueId()).orElse(null);
        if (playing() && team != null && member != null && member.state() == State.ALIVE) {
            player.playerListName(text(player, "tab", component("team", colour(player, team.base.colour())), unparsed("name", player.getName())));
            var life = life(player);
            if (life.dead()) {
                if (life.ready(time())) spawn(player);
                else spectate(player);
            } else if (starting || !arena.contains(player.getWorld())) spawn(player);
            else {
                player.setGameMode(GameMode.SURVIVAL);
                refreshUpgrades(player);
            }
        } else if (arena.ready() && (playing() || session.state() == GameState.GAME_STATE_ENDING)) {
            spectate(player);
        } else if (member != null && member.state() == State.ALIVE) {
            player.setGameMode(GameMode.ADVENTURE);
            player.getInventory().clear();
            player.teleport(lobby);
            tell(player, "waiting", component("mutator", mutator(player)));
        }
    }

    void quit(Player player) {
        api.sidebars().hide(player);
        player.playerListName(null);
    }

    private void spawn(Player player) {
        var team = team(player);
        var life = life(player);
        if (player.isDead()) return;
        player.closeInventory();
        session.spectators().remove(player);
        player.teleport(arena.spawn(team.base));
        player.setGameMode(GameMode.SURVIVAL);
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        var health = player.getAttribute(Attribute.MAX_HEALTH);
        if (health != null) player.setHealth(health.getValue());
        player.setFoodLevel(20);
        player.setSaturation(5);
        player.setFireTicks(0);
        player.setFallDistance(0);
        player.setNoDamageTicks(0);
        player.setExp(0);
        player.setLevel(0);
        life.respawn(time(), settings.protection());
        gear.spawn(player, life.loadout, team.base.colour(), team.progress);
        refreshUpgrades(player);
    }

    void spectate(Player player) {
        if (player.isDead()) return;
        session.spectators().makeSpectator(player);
        player.teleport(arena.overlook());
    }

    void postRespawn(Player player) {
        var life = life(player);
        if (playing() && life != null && life.ready(time())
            && session.participant(player.getUniqueId()).filter(p -> p.state() == State.ALIVE).isPresent()) spawn(player);
        else if (arena.ready()) spectate(player);
    }

    void death(Player player, GameSession.EliminationCause cause) {
        var life = life(player);
        var team = team(player);
        if (life == null || team == null || life.dead()) return;
        var victim = session.participant(player.getUniqueId()).orElseThrow();
        var where = player.getLocation();
        api.cosmetics().death(player, where);
        if (life.die(team.hasBed(), time(), settings.respawn())) {
            var attackers = session.consumeHitHistory(victim.uuid());
            session.stat(victim.uuid(), "deaths", 1);
            if (attackers.isEmpty()) {
                broadcast("death.environment", unparsed("victim", victim.name()));
            } else {
                var killer = session.participant(attackers.getFirst()).orElseThrow();
                session.stat(killer.uuid(), "kills", 1);
                attackers.subList(1, attackers.size()).forEach(id -> session.stat(id, "assists", 1));
                killer.player().ifPresent(attacker -> api.cosmetics().kill(attacker, player, where, false));
                broadcast("death.killed", unparsed("victim", victim.name()), unparsed("killer", killer.name()));
            }
            return;
        }
        session.eliminate(victim, cause);
    }

    void eliminated(ParticipantEliminatedEvent event) {
        if (!playing() || event.session() != session || !assignments.containsKey(event.participant().uuid())) return;
        var victim = event.participant();
        var team = assignments.get(victim.uuid());
        session.stat(victim.uuid(), "final_deaths", 1);
        event.killer().ifPresent(killer -> {
            session.stat(killer.uuid(), "final_kills", 1);
            killer.player().ifPresent(attacker -> victim.player().ifPresent(player ->
                api.cosmetics().kill(attacker, player, player.getLocation(), true)));
        });
        if (event.cause() == GameSession.EliminationCause.DISCONNECTED) {
            victim.player().ifPresent(player -> api.cosmetics().death(player, player.getLocation()));
        }
        if (!team.roster.alive()) {
            if (team.removeBed()) arena.bed(team.base, false);
            broadcast("team-eliminated", component("team", colour(null, team.base.colour())));
        }
    }

    BedWarsTeam bed(Block block) { return beds.get(BedWarsArena.point(block)); }

    void hitEgg(Player actor, BedWarsTeam team, Location where) {
        if (team.contains(actor)) return;
        int remaining = team.hit(settings.eggs(), time());
        if (remaining == 0) breakObjective(actor, team, where);
        else if (remaining > 0) tell(actor, "eggwars.hit", number("remaining", remaining));
    }

    void breakObjective(Player actor, BedWarsTeam team, Location where) {
        if (!team.removeBed()) return;
        arena.bed(team.base, false);
        recordObjectiveLoss(team);
        boolean egg = settings.mode().eggWars();
        session.stat(actor.getUniqueId(), egg ? "eggs_broken" : "beds_broken", 1);
        api.cosmetics().objective(actor, where, egg ? "egg" : "bed");
        broadcast(egg ? "eggwars.broken" : "bed-broken", unparsed("player", actor.getName()),
            component("team", colour(null, team.base.colour())));
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.playSound(player, Sound.ENTITY_ENDER_DRAGON_GROWL, 0.65f, 1.25f);
            if (team.contains(player)) player.showTitle(Title.title(
                text(player, egg ? "eggwars.lost-title" : "bed-lost-title"), text(player, "bed-lost-subtitle")));
        }
    }

    private void recordObjectiveLoss(BedWarsTeam team) {
        String stat = settings.mode().eggWars() ? "eggs_lost" : "beds_lost";
        team.roster.members().forEach(id -> session.stat(id, stat, 1));
    }

    private void play(long ticks) {
        for (var member : session.alive()) member.player().ifPresent(player -> playerTick(player, ticks));
        if (endIfDecided()) return;
        utility.tick(ticks);
        supplies.tick(ticks);
        if (ticks % 5 == 0) trapCheck(ticks);
        if (ticks % 20 == 0) {
            long seconds = ticks / 20;
            if (seconds == settings.bedsAt()) destroyBeds();
            if (seconds == settings.dragonsAt()) releaseDragons();
            if (seconds >= settings.dragonsAt() && (seconds - settings.dragonsAt()) % settings.dragonAttack() == 0) targetDragons();
            if (seconds == settings.limit()) finish(null);
        }
    }

    private void playerTick(Player player, long ticks) {
        var life = life(player);
        if (life == null) return;
        if (life.dead() && life.ready(ticks)) spawn(player);
        if (life.dead() && ticks % 20 == 0) player.sendActionBar(text(player, "respawn", number("seconds", life.seconds(ticks))));
        if (!fighter(player)) return;
        if (player.getY() < settings.layout().height() - settings.layout().voidOffset()) {
            player.setHealth(0);
        } else if (ticks % 20 == 0) {
            refreshUpgrades(player);
        }
    }

    void refreshUpgrades(Player player) {
        var team = team(player);
        int haste = team.progress.level(Upgrade.MINER);
        if (haste > 0) effect(player, PotionEffectType.HASTE, 3, haste - 1);
        if (team.progress.level(Upgrade.HEAL) > 0 && BedWarsArena.near(team.base.center(), player.getLocation(), settings.layout().baseSize())) {
            effect(player, PotionEffectType.REGENERATION, 3, 0);
        }
    }

    private void trapCheck(long ticks) {
        for (var home : teams) {
            if (!home.roster.alive()) continue;
            var present = new LinkedHashSet<UUID>();
            for (Player player : arena.world().getPlayers()) {
                if (!fighter(player) || home.contains(player)
                    || !BedWarsArena.near(home.base.center(), player.getLocation(), settings.trapRadius())) continue;
                UUID id = player.getUniqueId();
                present.add(id);
                if (home.intruders.contains(id)) continue;
                Trap trap = home.progress.trigger(life(player).milkUntil > ticks);
                if (trap != null) trigger(home, trap, player);
            }
            home.intruders.retainAll(present);
            home.intruders.addAll(present);
        }
    }

    private void trigger(BedWarsTeam home, Trap trap, Player intruder) {
        int duration = shops.catalog.traps.get(trap).duration();
        switch (trap) {
            case ALARM -> {
                intruder.removePotionEffect(PotionEffectType.INVISIBILITY);
                effect(intruder, PotionEffectType.GLOWING, duration, 0);
            }
            case BLIND -> {
                effect(intruder, PotionEffectType.BLINDNESS, duration, 0);
                effect(intruder, PotionEffectType.SLOWNESS, duration, 0);
            }
            case COUNTER -> home.roster.members().forEach(id -> {
                Player defender = Bukkit.getPlayer(id);
                if (defender != null && fighter(defender)
                    && BedWarsArena.near(home.base.center(), defender.getLocation(), settings.trapRadius())) {
                    effect(defender, PotionEffectType.SPEED, duration, 1);
                    effect(defender, PotionEffectType.JUMP_BOOST, duration, 1);
                }
            });
            case FATIGUE -> effect(intruder, PotionEffectType.MINING_FATIGUE, duration, 0);
        }
        for (var id : home.roster.members()) {
            Player defender = Bukkit.getPlayer(id);
            if (defender != null) tell(defender, "trap-triggered", component("trap", text(defender, "traps." + key(trap))),
                unparsed("player", intruder.getName()));
        }
    }

    private void destroyBeds() {
        for (var team : teams) {
            if (team.removeBed()) {
                arena.bed(team.base, false);
                recordObjectiveLoss(team);
            }
        }
        broadcast(settings.mode().eggWars() ? "eggwars.destroyed" : "beds-destroyed");
    }

    private void releaseDragons() {
        for (var team : teams) {
            if (!team.roster.alive()) continue;
            int count = 1 + team.progress.level(Upgrade.DRAGON);
            for (int index = 0; index < count; index++) {
                var where = arena.at(team.base.center()).add(0, 18 + 4 * index, 0);
                var dragon = arena.world().spawn(where, EnderDragon.class, entity -> {
                    entity.setPersistent(false);
                    entity.setPhase(EnderDragon.Phase.CIRCLING);
                    entity.setPodium(arena.overlook());
                });
                dragons.put(dragon, team);
            }
        }
        broadcast("dragons");
    }

    private void targetDragons() {
        dragons.forEach((dragon, owner) -> {
            if (!dragon.isValid()) return;
            var target = arena.world().getPlayers().stream().filter(this::fighter).filter(player -> !owner.contains(player))
                .min(java.util.Comparator.comparingDouble(player -> player.getLocation().distanceSquared(dragon.getLocation())));
            target.ifPresent(player -> {
                var from = dragon.getLocation().add(0, 2, 0);
                var velocity = player.getLocation().add(0, 0.5, 0).subtract(from).toVector().normalize();
                dragon.launchProjectile(DragonFireball.class, velocity, fireball -> {
                    fireball.setDirection(velocity);
                    fireball.setIsIncendiary(false);
                });
            });
        });
    }

    BedWarsTeam dragonOwner(org.bukkit.entity.Entity source) {
        if (source instanceof org.bukkit.entity.ComplexEntityPart part) source = part.getParent();
        if (source instanceof org.bukkit.entity.Projectile projectile && projectile.getShooter() instanceof EnderDragon dragon)
            return dragons.get(dragon);
        if (source instanceof org.bukkit.entity.AreaEffectCloud cloud && cloud.getSource() instanceof EnderDragon dragon)
            return dragons.get(dragon);
        return dragons.get(source);
    }

    private boolean endIfDecided() {
        var remaining = teams.stream().filter(team -> team.roster.alive()).toList();
        if (remaining.size() > 1) return false;
        finish(remaining.isEmpty() ? null : remaining.getFirst());
        return true;
    }

    private void finish(BedWarsTeam winner) {
        var winners = winner == null ? List.<Participant>of() : session.participants().stream()
            .filter(player -> winner.roster.members().contains(player.uuid())).toList();
        if (winner != null) {
            for (var id : assignments.keySet()) if (!winner.roster.members().contains(id)) session.stat(id, "losses", 1);
            api.cosmetics().victory(winners.stream().flatMap(member -> member.player().stream()).toList(), Duration.ofSeconds(recycleSeconds));
        }
        session.end(winners);
    }

    private List<Component> sidebar(Player viewer) {
        var lines = new ArrayList<Component>();
        if (playing() || !teams.isEmpty()) {
            if (playing()) {
                var next = nextEvent(time() / 20);
                lines.add(text(viewer, "sidebar.event", component("event", text(viewer, "event." + next.name())),
                    unparsed("time", "%d:%02d".formatted(next.seconds() / 60, next.seconds() % 60))));
            }
            for (var base : arena.plan().bases) {
                var team = teams.stream().filter(candidate -> candidate.base.equals(base)).findFirst().orElse(null);
                long alive = team == null ? 0 : team.roster.members().stream().filter(id -> session.participant(id)
                    .filter(p -> p.state() == State.ALIVE || p.state() == State.DISCONNECTED).isPresent()).count();
                String key = alive == 0 ? "out" : team.hasBed() ? "bed" : "alive";
                lines.add(text(viewer, "sidebar." + key, component("team", colour(viewer, base.colour())), number("count", alive)));
            }
        } else {
            lines.add(text(viewer, "sidebar.players", number("count", session.alive().size()), number("capacity", session.capacity())));
            if (session.state() == GameState.GAME_STATE_STARTING) {
                lines.add(text(viewer, "countdown", number("seconds", Math.ceilDiv(Math.max(0, countdownEnd - time()), 20))));
            }
        }
        lines.add(mutator(viewer));
        return lines;
    }

    private record NextEvent(String name, long seconds) {}

    private NextEvent nextEvent(long now) {
        var next = new NextEvent("limit", settings.limit() - now);
        next = earlier(next, "dragons", settings.dragonsAt(), now);
        next = earlier(next, settings.mode().eggWars() ? "eggs" : "beds", settings.bedsAt(), now);
        for (int time : settings.diamond().tierAt()) next = earlier(next, "diamond", time, now);
        for (int time : settings.emerald().tierAt()) next = earlier(next, "emerald", time, now);
        return next;
    }

    private static NextEvent earlier(NextEvent next, String name, long at, long now) {
        return at > now && at - now < next.seconds() ? new NextEvent(name, at - now) : next;
    }

    Component text(Audience viewer, String path, TagResolver... tags) {
        return api.messages().translate(viewer == null ? Audience.empty() : viewer, KEY + path, tags);
    }

    Component colour(Audience viewer, ArenaPlan.Colour colour) {
        return text(viewer, "team." + key(colour));
    }

    private Component mutator(Audience viewer) { return text(viewer, "mutator." + settings.mutator().id()); }
    void tell(Player player, String path, TagResolver... tags) { player.sendMessage(text(player, path, tags)); }
    void broadcast(String path, TagResolver... tags) { Bukkit.getOnlinePlayers().forEach(player -> tell(player, path, tags)); }
    static TagResolver number(String name, long value) { return unparsed(name, Long.toString(value)); }

    static void effect(Player player, PotionEffectType type, int seconds, int amplifier) {
        player.addPotionEffect(new PotionEffect(type, seconds * 20, amplifier, true, false, true));
    }

    private void closeEntities() {
        supplies.close();
        villagers.keySet().forEach(Villager::remove);
        villagers.clear();
        dragons.keySet().forEach(EnderDragon::remove);
        dragons.clear();
        utility.close();
    }

    void close() {
        Bukkit.getOnlinePlayers().forEach(this::quit);
        closeEntities();
        arena.retire(lobby);
    }
}
