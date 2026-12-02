package us.jcedeno.nexus.murdermystery;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Color;
import org.bukkit.FluidCollisionMode;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.murdermystery.MatchItems.Kind;
import us.jcedeno.nexus.murdermystery.RoleDraft.Role;
import us.jcedeno.nexus.murdermystery.Round.Bow;
import us.jcedeno.nexus.murdermystery.Round.Weapon;

/** Runs the authorized attack entry points and owns all in-flight match entities. */
final class MatchCombat {
    private static final long ARROW_LIFETIME = 20 * 12;
    private record Arrow(Player shooter, AbstractArrow entity, long expires) {}
    private record Thrown(Player shooter, ItemDisplay entity, KnifeFlight flight) {}

    private final MurderMysteryMatch match;
    private final NexusApi api;
    private final MatchSettings.Weapons settings;
    private final MatchItems items;
    private final MansionProps props;
    private final Map<UUID, Arrow> arrows = new HashMap<>();
    private final List<Thrown> knives = new ArrayList<>();

    MatchCombat(MurderMysteryMatch match, NexusApi api, MatchSettings.Weapons settings, MatchItems items,
                MansionProps props) {
        this.match = match;
        this.api = api;
        this.settings = settings;
        this.items = items;
        this.props = props;
    }

    void melee(Player attacker, Player victim, ItemStack held) {
        if (items.is(held, Kind.KNIFE) && match.canFight(attacker) && match.role(attacker).knife()) {
            match.strike(attacker, victim, Weapon.KNIFE);
        }
    }

    boolean tool(Player player, ItemStack held) {
        boolean knife = items.is(held, Kind.KNIFE);
        boolean sprint = items.is(held, Kind.SPRINT);
        boolean decoy = items.is(held, Kind.DECOY);
        if (!knife && !sprint && !decoy) {
            return false;
        }
        if (match.canFight(player) && match.role(player).knife()) {
            if (knife && match.cooldown(player, Kind.KNIFE, settings.throwCooldown())) {
                var start = player.getEyeLocation();
                var display = props.knife(start, held.clone());
                knives.add(new Thrown(player, display,
                    new KnifeFlight(start, settings.throwSpeed() / 20.0, settings.throwRange())));
                player.getWorld().playSound(start, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 0.8f, 1.3f);
            } else if (match.role(player) == Role.MURDERER && sprint
                && match.cooldown(player, Kind.SPRINT, settings.sprintCooldown())) {
                player.addPotionEffect(new PotionEffect(PotionEffectType.SPEED, settings.sprintDuration(), 1, false, false));
                player.playSound(player, Sound.ENTITY_FOX_AGGRO, 0.7f, 1.25f);
            } else if (match.role(player) == Role.MURDERER && decoy
                && match.cooldown(player, Kind.DECOY, settings.decoyCooldown())) {
                decoy(player);
            }
        }
        return true;
    }

    private void decoy(Player player) {
        Location eye = player.getEyeLocation();
        var world = eye.getWorld();
        var direction = eye.getDirection();
        var wall = world.rayTraceBlocks(eye, direction, 12, FluidCollisionMode.NEVER, true);
        Location at = wall == null ? eye.clone().add(direction.multiply(12))
            : wall.getHitPosition().toLocation(world);
        world.playSound(at, Sound.ENTITY_PLAYER_DEATH, 1, 1);
        world.spawnParticle(Particle.DUST, at, 15, 0.35, 0.35, 0.35, new Particle.DustOptions(Color.GRAY, 1));
    }

    void shoot(Player player, EntityShootBowEvent event) {
        if (!match.canFight(player) || !items.is(event.getBow(), Kind.BOW) || !items.is(event.getConsumable(), Kind.ARROW)
            || !(event.getProjectile() instanceof AbstractArrow arrow) || match.bow(player) == Bow.NONE
            || !match.cooldown(player, Kind.BOW, settings.arrowCooldown())) {
            event.setCancelled(true);
            return;
        }
        arrow.setPickupStatus(AbstractArrow.PickupStatus.DISALLOWED);
        arrow.setPersistent(false);
        arrows.put(arrow.getUniqueId(), new Arrow(player, arrow, match.ticks() + ARROW_LIFETIME));
        match.usedBow(player);
        api.cosmetics().projectile(player, arrow);
    }

    void arrowHit(ProjectileHitEvent event) {
        Arrow shot = arrows.remove(event.getEntity().getUniqueId());
        if (shot == null) {
            return;
        }
        event.setCancelled(true);
        shot.entity.remove();
        if (event.getHitEntity() instanceof Player victim) {
            match.strike(shot.shooter, victim, Weapon.BOW);
        }
    }

    void tick(long ticks) {
        arrows.values().removeIf(arrow -> {
            if (!arrow.entity.isValid() || arrow.expires <= ticks) {
                arrow.entity.remove();
                return true;
            }
            return false;
        });
        // Remove the current knife before applying a hit. End-of-round cleanup may clear the rest.
        for (Thrown knife : List.copyOf(knives)) {
            if (!match.canFight(knife.shooter)) {
                remove(knife);
                continue;
            }
            var step = knife.flight.advance(entity -> entity instanceof Player player
                && !player.equals(knife.shooter) && match.canFight(player));
            if (step.finished()) {
                remove(knife);
                if (step.victim() != null) {
                    match.strike(knife.shooter, step.victim(), Weapon.KNIFE);
                }
            } else {
                knife.entity.teleport(step.end());
            }
        }
    }

    private void remove(Thrown knife) {
        knives.remove(knife);
        knife.entity.remove();
    }

    void removePlayer(Player player) {
        knives.stream().filter(knife -> knife.shooter.equals(player)).toList().forEach(this::remove);
        arrows.values().removeIf(arrow -> {
            if (!arrow.shooter.equals(player)) {
                return false;
            }
            arrow.entity.remove();
            return true;
        });
    }

    void clear() {
        knives.forEach(knife -> knife.entity.remove());
        knives.clear();
        arrows.values().forEach(arrow -> arrow.entity.remove());
        arrows.clear();
    }
}
