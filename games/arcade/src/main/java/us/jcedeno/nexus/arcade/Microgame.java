package us.jcedeno.nexus.arcade;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.util.Vector;
import us.jcedeno.nexus.arcade.ArcadeArena.Cell;
import us.jcedeno.nexus.arcade.ArcadeSettings.Mode;

/** Common lifecycle and scoring for one game in a session. */
abstract class Microgame {
    record Outcome(Set<UUID> winners, Map<UUID, Integer> performance, Map<UUID, Integer> bonus) {}

    final ArcadeMatch match;
    final ArcadeArena arena;
    final Mode mode;
    final int radius;
    final Random random;
    final Map<Cell, Material> layout = new LinkedHashMap<>();
    final Set<UUID> active = new LinkedHashSet<>();
    final Map<UUID, Integer> performance = new LinkedHashMap<>();
    final Map<UUID, Integer> bonus = new LinkedHashMap<>();
    long tick;
    Outcome outcome;
    private boolean started;

    Microgame(ArcadeMatch match, Mode mode, Random random) {
        this.match = match;
        this.mode = mode;
        this.arena = match.arena;
        this.radius = match.settings.radius(mode);
        this.random = random;
    }

    abstract void build();
    abstract void start();
    abstract void play();
    abstract void checkOutcome();

    void use(Player player, PlayerInteractEvent event) {}
    void useOnEntity(Player player) {}
    void hit(Player attacker, Player victim) {}
    void projectile(Projectile projectile, Player victim) {}
    void move(PlayerMoveEvent event) {}
    boolean canWait(Player player) { return false; }
    void viewer(Player viewer) {}
    void leaving(UUID player) {}
    void close() {}

    final void begin(Collection<UUID> entrants) {
        active.addAll(entrants);
        entrants.forEach(id -> performance.put(id, 0));
        started = true;
        start();
    }

    final void advance() {
        tick++;
        for (Player player : players()) {
            Location location = player.getLocation();
            if (!inBounds(location)) {
                fell(player);
            }
        }
        if (outcome == null) {
            play();
        }
        if (outcome == null) {
            checkOutcome();
        }
    }

    final boolean playing(Player player) {
        return started && outcome == null && active.contains(player.getUniqueId()) && player.getWorld() == arena.world();
    }

    boolean inBounds(Location location) {
        return location.getWorld() == arena.world() && location.getY() > arena.floorY() - 3
            && location.getY() < arena.floorY() + 12 && Math.abs(location.getBlockX()) <= radius + 3
            && Math.abs(location.getBlockZ()) <= radius + 3;
    }

    void fell(Player player) {
        eliminated(player);
    }

    final void withdraw(UUID id) {
        performance.remove(id);
        bonus.remove(id);
        if (active.remove(id)) {
            leaving(id);
        }
    }

    final void eliminated(Player player) {
        UUID id = player.getUniqueId();
        if (active.remove(id)) {
            death(player, null, true);
            leaving(id);
            match.spectate(player);
            announce("eliminated", ArcadeMatch.name(player.getName()));
        }
    }

    final void death(Player victim, Player killer, boolean finalKill) {
        match.stat(victim.getUniqueId(), "deaths", 1);
        var hooks = match.api.cosmetics();
        var at = victim.getLocation();
        hooks.death(victim, at);
        if (killer != null) {
            match.stat(killer.getUniqueId(), "kills", 1);
            hooks.kill(killer, victim, at, finalKill);
        }
    }

    final void finish(Collection<UUID> winners) {
        if (outcome == null) {
            var eligible = new LinkedHashSet<>(winners);
            eligible.retainAll(performance.keySet());
            outcome = new Outcome(Set.copyOf(eligible), Map.copyOf(performance), Map.copyOf(bonus));
        }
    }

    final List<UUID> best(Collection<UUID> candidates) {
        return RoundRules.best(candidates, id -> performance.getOrDefault(id, 0));
    }

    final List<Player> players() {
        return active.stream().map(match::online).flatMap(java.util.Optional::stream).toList();
    }

    final void announce(String key, TagResolver... tags) {
        match.announce(mode.id() + "." + key, tags);
    }

    final void tell(Player player, String key, TagResolver... tags) {
        match.tell(player, mode.id() + "." + key, tags);
    }

    final void action(Player player, String key, TagResolver... tags) {
        player.sendActionBar(match.text(player, mode.id() + "." + key, tags));
    }

    final void stat(UUID id, String key) {
        match.stat(id, mode.id() + "_" + key, 1);
    }

    final ItemStack item(Player player, Material material, String key) {
        var item = ItemStack.of(material);
        item.editMeta(meta -> meta.displayName(match.text(player, mode.id() + "." + key)));
        return item;
    }

    final void floor(Material material, int halfWidth, int near, int far) {
        for (int x = -halfWidth; x <= halfWidth; x++) {
            for (int z = near; z <= far; z++) {
                layout.put(new Cell(x, 0, z), material);
            }
        }
    }

    final void walls(Material material, int height) {
        for (int i = -radius; i <= radius; i++) {
            for (int y = 1; y <= height; y++) {
                layout.put(new Cell(i, y, -radius), material);
                layout.put(new Cell(i, y, radius), material);
                layout.put(new Cell(-radius, y, i), material);
                layout.put(new Cell(radius, y, i), material);
            }
        }
    }

    final void cover(Material material, int spacing) {
        for (int x = -radius + spacing; x <= radius - spacing; x += spacing) {
            for (int z = -radius + spacing; z <= radius - spacing; z += spacing) {
                if (Math.abs(x) <= 1 && Math.abs(z) <= 1) {
                    continue;
                }
                layout.put(new Cell(x, 1, z), material);
                if (random.nextBoolean()) {
                    layout.put(new Cell(x, 2, z), material);
                }
            }
        }
    }

    final Location inward(int x, int z) {
        var spawn = arena.feet(x, z);
        return spawn.setDirection(new Vector(-x, 0, -z));
    }
}
