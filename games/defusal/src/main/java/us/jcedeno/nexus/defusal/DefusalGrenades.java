package us.jcedeno.nexus.defusal;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowball;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

final class DefusalGrenades {
    private record Flight(Snowball entity, String id, long expires) {}
    private record Cloud(BlockDisplay display, Location center, long expires) {}
    private final DefusalMatch match;
    private final Map<UUID, Flight> flying = new HashMap<>();
    private final List<Cloud> clouds = new ArrayList<>();

    DefusalGrenades(DefusalMatch match) { this.match = match; }

    void toss(Player player, String id, Material model) {
        match.interrupt(player);
        player.getInventory().setItemInMainHand(null);
        var entity = player.launchProjectile(Snowball.class, player.getEyeLocation().getDirection().multiply(1.05),
            ball -> ball.setItem(org.bukkit.inventory.ItemStack.of(model)));
        flying.put(entity.getUniqueId(), new Flight(entity, id, match.clock() + match.rules().utility().grenadeLifetime()));
        match.cosmetics().projectile(player, entity);
    }

    boolean land(Entity entity) {
        var flight = flying.remove(entity.getUniqueId());
        if (flight == null) return false;
        entity.remove();
        if (match.fighting()) burst(flight.id(), entity.getLocation());
        return true;
    }

    void tick(long now) {
        for (var flight : List.copyOf(flying.values())) {
            if (!flight.entity().isValid()) flying.remove(flight.entity().getUniqueId());
            else if (now >= flight.expires()) land(flight.entity());
        }
        var iterator = clouds.iterator();
        while (iterator.hasNext()) {
            var cloud = iterator.next();
            if (now >= cloud.expires()) {
                cloud.display().remove();
                iterator.remove();
            } else if (now % 4 == 0) {
                var at = cloud.center();
                double spread = match.rules().utility().smokeRadius() / 2;
                at.getWorld().spawnParticle(Particle.CAMPFIRE_COSY_SMOKE, at, 25, spread, spread * .7, spread, .01);
            }
        }
    }

    private void burst(String id, Location position) {
        var at = position.clone().add(0, .25, 0);
        var config = match.rules().utility();
        var world = at.getWorld();
        if (id.equals("smoke")) {
            smoke(at, config);
            world.playSound(at, Sound.BLOCK_FIRE_EXTINGUISH, 1, .9f);
            return;
        }
        boolean flash = id.equals("flash");
        double radius = flash ? config.flashRadius() : config.concussionRadius();
        world.spawnParticle(flash ? Particle.FLASH : Particle.GUST, at, 1);
        world.playSound(at, flash ? Sound.BLOCK_AMETHYST_BLOCK_BREAK : Sound.ENTITY_WIND_CHARGE_WIND_BURST, 1, 1);
        for (Player target : world.getPlayers()) {
            if (!match.living(target)) continue;
            var eye = target.getEyeLocation();
            var toward = at.toVector().subtract(eye.toVector());
            double distance = toward.length();
            if (distance >= radius || distance < .05) continue;
            toward.multiply(1 / distance);
            if (world.rayTraceBlocks(eye, toward, distance, FluidCollisionMode.NEVER, true) != null) continue;
            double exposure = 1 - distance / radius;
            if (flash) {
                if (eye.getDirection().dot(toward) < .2) continue;
                target.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS,
                    Math.max(10, (int) (config.flashTicks() * exposure)), 0, false, false));
            } else {
                target.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, config.concussionTicks(), 1, false, false));
                target.setVelocity(toward.multiply(-.7 * exposure).setY(.2));
            }
            match.interrupt(target);
        }
    }

    private void smoke(Location at, DefusalRules.Utility config) {
        float radius = (float) config.smokeRadius();
        float scale = 2 * radius;
        var cloud = at.getWorld().spawn(at, BlockDisplay.class, display -> {
            display.setPersistent(false);
            display.setBlock(Material.GRAY_STAINED_GLASS.createBlockData());
            display.setTransformation(new Transformation(new Vector3f(-radius, -.3f, -radius), new Quaternionf(),
                new Vector3f(scale, scale * .72f, scale), new Quaternionf()));
        });
        clouds.add(new Cloud(cloud, at, match.clock() + config.smokeTicks()));
    }

    void clear() {
        flying.values().forEach(flight -> flight.entity().remove());
        flying.clear();
        clouds.forEach(cloud -> cloud.display().remove());
        clouds.clear();
    }
}
