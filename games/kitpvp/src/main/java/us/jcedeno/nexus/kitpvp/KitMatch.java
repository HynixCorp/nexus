package us.jcedeno.nexus.kitpvp;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.unparsed;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.random.RandomGenerator;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.client.progression.ProgressionClient;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.game.loot.ItemRoll;

final class KitMatch {
    final Plugin plugin;
    final NexusApi api;
    final Arena arena;
    final KitRules rules;
    final KitLayouts layouts;
    final Combat combat;

    private final Map<UUID, Combat.Fighter> fighters = new HashMap<>();
    private final CombatStats stats;
    private final ArenaEvents events;
    private final Clock clock;
    private final ProgressionClient progression;
    private final RandomGenerator random = RandomGenerator.getDefault();
    private long ticks;

    KitMatch(Plugin plugin, NexusApi api, Arena arena, KitRules rules, Clock clock, CombatStats.Sink sink,
             ProgressionClient progression) {
        this.plugin = plugin;
        this.api = api;
        this.arena = arena;
        this.rules = rules;
        this.clock = clock;
        this.progression = progression;
        combat = new Combat(rules);
        stats = new CombatStats(clock, sink);
        layouts = new KitLayouts(plugin, api.standalone(), rules.kits().keySet());
        events = new ArenaEvents(this);
    }

    void start() {
        api.status().gameState(us.jcedeno.nexus.proto.v1.GameState.GAME_STATE_WAITING);
        api.status().metadata("mode", "ffa");
        plugin.getServer().getScheduler().runTaskTimer(plugin, this::tick, 1, 1);
        plugin.getServer().getOnlinePlayers().forEach(this::join);
    }

    Combat.Fighter fighter(Player player) { return fighters.get(player.getUniqueId()); }
    long ticks() { return ticks; }

    void join(Player player) {
        var fighter = new Combat.Fighter(player, arena.main(), rules.defaultKit());
        fighters.put(fighter.id(), fighter);
        if (!player.isDead()) {
            returnToSpawn(fighter, arena.main());
        }
        tell(player, "welcome");
        api.sidebars().show(player, p -> text(p, "sidebar.title"), p -> sidebar(fighter), 10);
        // The proxy writes its new location just after Paper admits the connection.
        fighter.nextProfileRead = ticks + 40;
    }

    void quit(Player player) {
        var fighter = fighter(player);
        if (fighter == null) return;
        var death = combat.logout(fighter, ticks);
        if (death != null) {
            // Clear the equipment before Paper saves the connection. A rejoin starts on a new life.
            player.getInventory().clear();
            finishDeath(death, player.getLocation(), true);
        }
        fighters.remove(fighter.id());
        api.sidebars().hide(player);
    }

    void death(Combat.Fighter fighter) {
        if (fighter.life != null) finishDeath(combat.death(fighter, ticks), fighter.player.getLocation(), false);
    }

    private void finishDeath(Combat.Death death, Location at, boolean loggedOut) {
        var victim = death.victim().player;
        var cosmetics = NexusApi.get().cosmetics();
        cosmetics.death(victim, at);
        if (loggedOut) broadcast(death.victim().room, "combat-log", component("victim", name(victim)));
        var winner = death.killer();
        if (winner == null) return;
        cosmetics.kill(winner.player, victim, at, false);
        broadcast(winner.room, "eliminated", component("victim", name(victim)), component("killer", name(winner.player)));
        if (!death.rewarded()) {
            tell(winner.player, "repeat");
            return;
        }
        var kit = rules.kits().get(winner.kit);
        if (api.standalone()) {
            winner.player.getPersistentDataContainer().set(key("mastery_" + kit.id()), PersistentDataType.LONG,
                mastery(winner, kit) + 1);
        }
        var reward = rules.streaks().reward(winner.streak);
        stats.record(death, kit, !reward.isEmpty());
        if (!reward.isEmpty()) {
            if (!winner.room.sumo()) give(winner.player, reward);
            tell(winner.player, winner.room.sumo() ? "milestone" : "reward", unparsed("streak", Integer.toString(winner.streak)));
            cosmetics.objective(winner.player, at, "streak");
        }
        if (winner.streak == rules.streaks().bountyThreshold()) {
            broadcast(winner.room, "bounty-start", component("player", name(winner.player)),
                unparsed("streak", Integer.toString(winner.streak)));
        }
        if (death.bountyClaimed()) {
            if (!winner.room.sumo()) give(winner.player, rules.streaks().bountyItems());
            broadcast(winner.room, "bounty-claim", component("killer", name(winner.player)), component("victim", name(victim)));
        }
    }

    void returnToSpawn(Combat.Fighter fighter, Arena.Room room) {
        if (fighter.moving || fighter.player.isDead()) return;
        if (fighter.tagged(ticks)) {
            tell(fighter.player, "combat");
            return;
        }
        fighter.moving = true;
        Player player = fighter.player;
        player.closeInventory();
        Schedulers.onMain(plugin, player.teleportAsync(arena.spawn(room)), (teleported, failure) -> {
            if (fighter(player) != fighter) return;
            fighter.moving = false;
            if (failure != null || !Boolean.TRUE.equals(teleported)) {
                tell(player, "arena-unavailable");
                return;
            }
            if (!room.equals(fighter.room)) {
                fighter.room = room;
                fighter.kit = room.mixed() ? rules.defaultKit() : room.id();
            }
            equip(fighter);
        });
    }

    void equip(Combat.Fighter fighter) {
        combat.begin(fighter);
        Player player = fighter.player;
        var kit = rules.kits().get(fighter.kit);
        player.setGameMode(GameMode.ADVENTURE);
        player.setFireTicks(0);
        player.setFallDistance(0);
        player.setAbsorptionAmount(0);
        player.setFoodLevel(20);
        player.setSaturation(5);
        var health = player.getAttribute(Attribute.MAX_HEALTH);
        player.setHealth(health == null ? 20 : health.getValue());
        player.getActivePotionEffects().forEach(effect -> player.removePotionEffect(effect.getType()));
        var inventory = player.getInventory();
        inventory.clear();
        player.setItemOnCursor(null);
        kit.kit().apply(player, random);
        int firstSlot = kit.kit().items().keySet().stream().mapToInt(Integer::intValue).min().orElseThrow();
        var weapon = inventory.getItem(firstSlot);
        long kills = mastery(fighter, kit);
        if (weapon != null && (kit.level(kills) > 1 || gilded(fighter, kit))) {
            weapon.editMeta(meta -> meta.customName(text(player, gilded(fighter, kit) ? "menu.gilded-name" : "menu.mastery-name",
                component("kit", kitName(player, kit.id())), unparsed("level", Integer.toString(kit.level(kills))))));
            inventory.setItem(firstSlot, weapon);
        }
        layouts.apply(player, kit.id());
        inventory.setHeldItemSlot(0);
    }

    boolean atSpawn(Combat.Fighter fighter) {
        return fighter != null && fighter.life != null && !fighter.moving && !fighter.dropped
            && arena.safe(fighter.room, fighter.player.getLocation());
    }

    void moved(Combat.Fighter fighter, Location to) {
        if (fighter.moving || fighter.life == null || to.getWorld() != arena.world()) return;
        if (!fighter.dropped && to.getY() <= arena.floor + 2) {
            fighter.dropped = true;
            fighter.protectedUntil = ticks + 20L * rules.protectionSeconds();
            tell(fighter.player, "entered", component("arena", roomName(fighter.player, fighter.room)));
        }
    }

    boolean inCombatArea(Combat.Fighter fighter) {
        return fighter != null && fighter.ready(ticks) && fighter.player.getWorld() == arena.world()
            && !arena.safe(fighter.room, fighter.player.getLocation());
    }

    boolean opponents(Combat.Fighter attacker, Combat.Fighter victim) {
        return inCombatArea(attacker) && inCombatArea(victim) && attacker != victim && attacker.room.equals(victim.room);
    }

    boolean allowMove(Combat.Fighter fighter, Location from, Location to) {
        return !(fighter.dropped && arena.safe(fighter.room, to) && !arena.safe(fighter.room, from));
    }

    long mastery(Combat.Fighter fighter, KitRules.Loadout kit) {
        if (api.standalone()) {
            return fighter.player.getPersistentDataContainer().getOrDefault(key("mastery_" + kit.id()),
                PersistentDataType.LONG, 0L);
        }
        return fighter.mastery.getOrDefault(kit.stat(), 0L);
    }

    boolean gilded(Combat.Fighter fighter, KitRules.Loadout kit) {
        return kit.hasAppearance(mastery(fighter, kit)) && fighter.player.getPersistentDataContainer()
            .getOrDefault(key("style_" + kit.id()), PersistentDataType.BOOLEAN, false);
    }

    void style(Combat.Fighter fighter, KitRules.Loadout kit) {
        Player player = fighter.player;
        if (!atSpawn(fighter)) {
            tell(player, "spawn-only");
            return;
        }
        if (!kit.hasAppearance(mastery(fighter, kit))) {
            tell(player, "style-locked", unparsed("kills", Integer.toString(kit.appearanceKills())));
            return;
        }
        player.getPersistentDataContainer().set(key("style_" + kit.id()), PersistentDataType.BOOLEAN, !gilded(fighter, kit));
        tell(player, "style-applied");
        if (fighter.kit.equals(kit.id())) equip(fighter);
    }

    void selectKit(Combat.Fighter fighter, KitRules.Loadout kit) {
        if (!atSpawn(fighter)) {
            tell(fighter.player, "spawn-only");
        } else if (!fighter.room.mixed() && !fighter.room.id().equals(kit.id())) {
            tell(fighter.player, "fixed-kit");
        } else {
            fighter.kit = kit.id();
            equip(fighter);
            tell(fighter.player, "kit-selected", component("kit", kitName(fighter.player, kit.id())));
        }
    }

    ItemStack roll(ItemRoll item) { return item.roll(random); }

    private void give(Player player, List<ItemRoll> items) {
        for (ItemRoll item : items) player.getInventory().addItem(roll(item));
    }

    private void loadMastery(Combat.Fighter fighter) {
        fighter.nextProfileRead = ticks + 600;
        if (progression == null) return;
        Schedulers.onMain(plugin, progression.getProfile(fighter.id(), fighter.id()), (result, error) -> {
            if (error != null || fighter(fighter.player) != fighter) return;
            fighter.mastery = result.getGamesList().stream().filter(game -> game.getGameType().equals("kitpvp")).findFirst()
                .map(game -> Map.copyOf(game.getLifetimeMap())).orElseGet(Map::of);
        });
    }

    private void tick() {
        ticks++;
        if (ticks % 20 == 0) combat.prune(ticks);
        boolean pulse = ticks % rules.pulseTicks() == 0;
        long seconds = clock.instant().getEpochSecond();
        for (var fighter : List.copyOf(fighters.values())) {
            if (fighter.nextProfileRead <= ticks) loadMastery(fighter);
            var player = fighter.player;
            if (fighter.life == null || fighter.moving || player.isDead()) continue;
            var at = player.getLocation();
            if (at.getWorld() != arena.world() || at.getY() < arena.floor - 4
                || !fighter.room.contains(at.getBlockX(), at.getBlockZ()) && at.getY() < arena.floor + 1) {
                player.setHealth(0);
                continue;
            }
            if (fighter.room.sumo()) {
                var health = player.getAttribute(Attribute.MAX_HEALTH);
                if (health != null && player.getHealth() < health.getValue()) player.setHealth(health.getValue());
            }
            moved(fighter, at);
            if (!fighter.dropped || !fighter.ready(ticks)) {
                if (ticks % 20 == 0) player.sendActionBar(text(player, "safe"));
            }
            events.tick(fighter, seconds, pulse);
        }
    }

    private List<Component> sidebar(Combat.Fighter fighter) {
        var player = fighter.player;
        return List.of(text(player, "sidebar.kills", unparsed("kills", Integer.toString(fighter.kills)),
                unparsed("deaths", Integer.toString(fighter.deaths))),
            text(player, "sidebar.streak", unparsed("streak", Integer.toString(fighter.streak)),
                unparsed("best", Integer.toString(fighter.best))),
            text(player, "sidebar.bounty", component("bounty", text(player,
                rules.streaks().bounty(fighter.streak) ? "sidebar.active" : "sidebar.inactive"))),
            text(player, "sidebar.event", component("event", events.name(fighter, clock.instant().getEpochSecond()))));
    }

    void broadcast(Arena.Room room, String key, TagResolver... args) {
        fighters.values().stream().filter(fighter -> fighter.room.equals(room))
            .forEach(fighter -> tell(fighter.player, key, args));
    }

    NamespacedKey key(String value) { return new NamespacedKey(plugin, value); }
    Component text(Audience viewer, String key, TagResolver... args) { return api.messages().translate(viewer, "kitpvp." + key, args); }
    void tell(Player player, String key, TagResolver... args) { api.messages().send(player, "kitpvp." + key, args); }
    Component kitName(Player viewer, String kit) { return text(viewer, "kit." + kit); }
    Component roomName(Player viewer, Arena.Room room) { return room.mixed() ? text(viewer, "menu.main") : kitName(viewer, room.id()); }

    private Component name(Player player) {
        // NexusCore manages the composed tab-list identity, including network roles and guild tags.
        var composed = player.playerListName();
        return composed == null ? player.displayName() : composed;
    }
}
