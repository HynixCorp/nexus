package us.jcedeno.nexus.arcade;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.player.PlayerInteractEvent;

/** Free-for-all railgun combat with block occlusion and a wind-powered dash. */
final class Quake extends RespawningGame {
    private final Material floor;
    private final Material cover;
    private final int spacing;
    private final long duration;
    private final int limit;
    private final int cooldown;
    private final double range;
    private final int dashCooldown;
    private final double dashSpeed;
    private final Map<UUID, Long> nextShot = new HashMap<>();
    private final Map<UUID, Long> nextDash = new HashMap<>();

    Quake(ArcadeMatch match, Random random) {
        super(match, ArcadeSettings.Mode.QUAKE, random);
        var settings = match.settings;
        floor = settings.material("arcade.quake.floor", true);
        cover = settings.material("arcade.quake.cover", true);
        spacing = settings.integer("arcade.quake.cover-spacing", 3, 12);
        duration = settings.ticks("arcade.quake.duration-seconds", 2, 600);
        limit = settings.integer("arcade.quake.frag-limit", 1, 200);
        cooldown = settings.integer("arcade.quake.shot-cooldown-ticks", 2, 100);
        range = settings.decimal("arcade.quake.range", 4, 60);
        dashCooldown = settings.integer("arcade.quake.dash-cooldown-ticks", 5, 200);
        dashSpeed = settings.decimal("arcade.quake.dash-speed", 0.2, 3);
    }

    @Override void build() {
        floor(floor, radius, -radius, radius);
        walls(cover, 3);
        cover(cover, spacing);
    }

    @Override void start() {
        players().forEach(this::spawn);
        announce("instructions", ArcadeMatch.number("limit", limit));
    }

    @Override void spawn(Player player) {
        int edge = radius - 1;
        int offset = random.nextInt(-radius + 2, radius - 1);
        int side = random.nextInt(4);
        int x = side == 0 ? -edge : side == 1 ? edge : offset;
        int z = side == 2 ? -edge : side == 3 ? edge : offset;
        match.spawn(player, inward(x, z));
        player.getInventory().setItem(0, item(player, Material.IRON_HOE, "railgun"));
        player.getInventory().setItem(1, item(player, Material.WIND_CHARGE, "dash"));
        protect(player);
    }

    @Override void play() {
        if (tick % 20 == 0) {
            players().forEach(player -> action(player, "score",
                ArcadeMatch.number("frags", performance.get(player.getUniqueId())), ArcadeMatch.number("limit", limit)));
        }
    }

    @Override void use(Player player, PlayerInteractEvent event) {
        if (event.getAction().isRightClick()) {
            useOnEntity(player);
        } else if (event.getAction().isLeftClick()) {
            fireIfEquipped(player);
        }
    }

    @Override void useOnEntity(Player player) {
        if (player.getInventory().getItemInMainHand().getType() == Material.WIND_CHARGE) {
            dash(player);
        } else {
            fireIfEquipped(player);
        }
    }

    @Override void hit(Player attacker, Player victim) {
        fireIfEquipped(attacker);
    }

    private void fireIfEquipped(Player player) {
        if (player.getInventory().getItemInMainHand().getType() == Material.IRON_HOE) {
            fire(player);
        }
    }

    private void fire(Player player) {
        UUID id = player.getUniqueId();
        if (nextShot.getOrDefault(id, 0L) > tick) {
            return;
        }
        nextShot.put(id, tick + cooldown);
        var eye = player.getEyeLocation();
        var trace = ArenaAim.trace(eye, range, entity -> entity instanceof Player target && !target.equals(player)
            && playing(target));
        var start = eye.toVector();
        var finish = trace == null ? start.clone().add(eye.getDirection().multiply(range)) : trace.getHitPosition();
        var step = finish.clone().subtract(start);
        int segments = Math.clamp((int) Math.ceil(step.length()), 1, 48);
        step.multiply(1.0 / segments);
        for (int i = 1; i <= segments; i++) {
            arena.world().spawnParticle(Particle.ELECTRIC_SPARK, start.add(step).toLocation(arena.world()), 1,
                0, 0, 0, 0);
        }
        player.playSound(player, Sound.ENTITY_FIREWORK_ROCKET_BLAST, 0.35f, 1.5f);
        if (trace != null && trace.getHitEntity() instanceof Player target && !protectedFromHit(target)) {
            death(target, player, false);
            stat(id, "frags");
            performance.merge(id, 1, Integer::sum);
            spawn(target);
            tell(player, "frag", ArcadeMatch.name(target.getName()));
            checkOutcome();
        }
    }

    private void dash(Player player) {
        UUID id = player.getUniqueId();
        if (nextDash.getOrDefault(id, 0L) > tick) {
            return;
        }
        nextDash.put(id, tick + dashCooldown);
        var direction = player.getLocation().getDirection().setY(0);
        if (direction.lengthSquared() > 1e-6) {
            direction.normalize().multiply(dashSpeed);
        }
        player.setVelocity(direction.setY(0.36));
        player.playSound(player, Sound.ENTITY_WIND_CHARGE_WIND_BURST, 0.8f, 1.1f);
        arena.world().spawnParticle(Particle.GUST_EMITTER_SMALL, player.getLocation(), 1);
    }

    @Override void checkOutcome() {
        var leaders = best(active);
        int top = leaders.isEmpty() ? 0 : performance.get(leaders.getFirst());
        if (active.size() <= 1 || tick >= duration || top >= limit) {
            finish(top > 0 || active.size() == 1 ? leaders : java.util.List.of());
        }
    }
}
