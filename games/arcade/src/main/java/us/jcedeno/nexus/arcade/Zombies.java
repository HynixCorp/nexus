package us.jcedeno.nexus.arcade;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Event.Result;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.arcade.ArcadeArena.Cell;

/** The first infected hunt finite-ammo survivors. Caught survivors join the infection. */
final class Zombies extends RespawningGame {
    private final long duration;
    private final long release;
    private final int ratio;
    private final int swordUses;
    private final int arrows;
    private final int survivorHealth;
    private final int infectedHealth;
    private final int hitImmunity;
    private final int spacing;
    private final Material floor;
    private final Material house;
    private final Material roof;
    private final Set<UUID> infected = new LinkedHashSet<>();
    private final Set<UUID> originalInfected = new LinkedHashSet<>();
    private final Map<UUID, Integer> health = new HashMap<>();
    private final Map<UUID, Integer> swings = new HashMap<>();
    private final Map<UUID, Long> hurtUntil = new HashMap<>();

    Zombies(ArcadeMatch match, Random random) {
        super(match, ArcadeSettings.Mode.ZOMBIES, random);
        var settings = match.settings;
        duration = settings.ticks("arcade.zombies.duration-seconds", 2, 600);
        release = settings.ticks("arcade.zombies.release-seconds", 0, 60);
        ratio = settings.integer("arcade.zombies.infected-player-ratio", 2, 24);
        swordUses = settings.integer("arcade.zombies.sword-uses", 1, 64);
        arrows = settings.integer("arcade.zombies.arrows", 1, 64);
        survivorHealth = settings.integer("arcade.zombies.survivor-health", 1, 20);
        infectedHealth = settings.integer("arcade.zombies.infected-health", 1, 20);
        hitImmunity = settings.integer("arcade.zombies.hit-immunity-ticks", 0, 40);
        spacing = settings.integer("arcade.zombies.house-spacing", 6, Math.min(14, 2 * radius - 6));
        floor = settings.material("arcade.zombies.floor", true);
        house = settings.material("arcade.zombies.house", true);
        roof = settings.material("arcade.zombies.roof", true);
    }

    @Override void build() {
        floor(floor, radius, -radius, radius);
        walls(Material.COBBLESTONE, 3);
        int start = -spacing / 2;
        while (start - spacing - 2 > -radius) {
            start -= spacing;
        }
        for (int x = start; x + 2 < radius; x += spacing) {
            for (int z = start; z + 2 < radius; z += spacing) {
                house(x, z);
            }
        }
    }

    private void house(int centerX, int centerZ) {
        int entrance = random.nextBoolean() ? 2 : -2;
        for (int x = -2; x <= 2; x++) {
            for (int z = -2; z <= 2; z++) {
                layout.put(new Cell(centerX + x, 4, centerZ + z), roof);
                if (Math.abs(x) == 2 || Math.abs(z) == 2) {
                    for (int y = 1; y <= 3; y++) {
                        boolean door = x == 0 && z == entrance && y < 3;
                        boolean window = z == 0 && Math.abs(x) == 2 && y == 2;
                        if (!door && !window) {
                            layout.put(new Cell(centerX + x, y, centerZ + z), house);
                        }
                    }
                }
            }
        }
    }

    @Override void start() {
        var shuffled = new ArrayList<>(players());
        Collections.shuffle(shuffled, random);
        int initial = RoundRules.minoritySize(shuffled.size(), ratio);
        for (int i = 0; i < initial; i++) {
            infected.add(shuffled.get(i).getUniqueId());
        }
        originalInfected.addAll(infected);
        for (Player player : shuffled) {
            spawn(player);
            tell(player, infected.contains(player.getUniqueId()) ? "infected" : "survivor");
        }
        if (release == 0) {
            announce("released");
        }
    }

    @Override void spawn(Player player) {
        UUID id = player.getUniqueId();
        boolean zombie = infected.contains(id);
        int zOffset = random.nextInt(Math.max(1, spacing / 2 - 2));
        int z = (zombie ? -1 : 1) * (radius - 1 - zOffset);
        match.spawn(player, inward(0, z));
        health.put(id, zombie ? infectedHealth : survivorHealth);
        protect(player);
        if (zombie) {
            player.getInventory().setHelmet(item(player, Material.ZOMBIE_HEAD, "infected-helmet"));
        } else {
            swings.put(id, swordUses);
            player.getInventory().setItem(0, item(player, Material.STONE_SWORD, "sword"));
            player.getInventory().setItem(1, item(player, Material.BOW, "bow"));
            player.getInventory().setItem(8, ItemStack.of(Material.ARROW, arrows));
        }
    }

    @Override void play() {
        if (tick == release) {
            announce("released");
        }
        if (tick % 20 == 0) {
            int count = (int) active.stream().filter(id -> !infected.contains(id)).count();
            long seconds = ((tick < release ? release : release + duration) - tick + 19) / 20;
            players().forEach(player -> action(player, tick < release ? "countdown" : "status",
                ArcadeMatch.number("seconds", seconds), ArcadeMatch.number("count", count),
                ArcadeMatch.number("health", health.get(player.getUniqueId()))));
        }
    }

    @Override boolean canWait(Player player) {
        return tick < release && infected.contains(player.getUniqueId());
    }

    @Override void move(PlayerMoveEvent event) {
        if (canWait(event.getPlayer()) && event.hasChangedPosition()) {
            var from = event.getFrom().clone();
            from.setYaw(event.getTo().getYaw());
            from.setPitch(event.getTo().getPitch());
            event.setTo(from);
        }
    }

    @Override void use(Player player, PlayerInteractEvent event) {
        if (!infected.contains(player.getUniqueId()) && event.getAction().isRightClick()
            && event.getItem() != null && event.getItem().getType() == Material.BOW) {
            event.setUseItemInHand(Result.ALLOW);
        }
    }

    @Override void hit(Player attacker, Player victim) {
        boolean zombie = infected.contains(attacker.getUniqueId());
        if (zombie) {
            attack(attacker, victim);
        } else if (attacker.getInventory().getItemInMainHand().getType() == Material.STONE_SWORD
            && swings.getOrDefault(attacker.getUniqueId(), 0) > 0 && attack(attacker, victim)) {
            int remaining = swings.merge(attacker.getUniqueId(), -1, Integer::sum);
            if (remaining == 0) {
                attacker.getInventory().setItem(0, null);
                tell(attacker, "sword-broke");
            }
        }
    }

    @Override void projectile(Projectile projectile, Player victim) {
        if (projectile instanceof Arrow && projectile.getShooter() instanceof Player shooter
            && victim != null && !infected.contains(shooter.getUniqueId())) {
            attack(shooter, victim);
        }
    }

    private boolean attack(Player attacker, Player victim) {
        UUID source = attacker.getUniqueId();
        UUID target = victim.getUniqueId();
        if (tick < release || !playing(attacker) || !playing(victim) || infected.contains(source) == infected.contains(target)
            || protectedFromHit(victim) || hurtUntil.getOrDefault(target, 0L) > tick) {
            return false;
        }
        hurtUntil.put(target, tick + hitImmunity);
        int remaining = health.merge(target, -1, Integer::sum);
        victim.playSound(victim, Sound.ENTITY_PLAYER_HURT, 0.7f, 1f);
        if (remaining > 0) {
            action(victim, "hurt", ArcadeMatch.number("health", remaining));
        } else {
            death(victim, attacker, false);
            performance.merge(source, 1, Integer::sum);
            if (infected.contains(source)) {
                stat(source, "infections");
                convert(victim);
            } else {
                stat(source, "infected_kills");
                spawn(victim);
            }
            checkOutcome();
        }
        return true;
    }

    private void convert(Player player) {
        infected.add(player.getUniqueId());
        spawn(player);
        tell(player, "turned");
    }

    @Override void fell(Player player) {
        death(player, null, false);
        if (infected.contains(player.getUniqueId())) {
            spawn(player);
        } else {
            convert(player);
        }
    }

    @Override void checkOutcome() {
        var survivors = active.stream().filter(id -> !infected.contains(id)).toList();
        boolean infectionRemains = active.stream().anyMatch(infected::contains);
        if (survivors.isEmpty()) {
            var winners = originalInfected.stream().filter(active::contains).toList();
            // If the original infected left, remaining infected can still close out the round.
            if (winners.isEmpty()) {
                winners = active.stream().filter(infected::contains).toList();
            }
            winners.forEach(id -> stat(id, "infected_wins"));
            finish(winners);
        } else if (!infectionRemains || tick >= release + duration) {
            survivors.forEach(id -> stat(id, "survivor_wins"));
            finish(survivors);
        }
    }
}
