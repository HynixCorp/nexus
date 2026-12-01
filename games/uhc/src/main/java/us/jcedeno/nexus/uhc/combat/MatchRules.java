package us.jcedeno.nexus.uhc.combat;

import static us.jcedeno.nexus.uhc.config.Rule.*;

import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.entity.AbstractHorse;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Tameable;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityMountEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.PotionSplashEvent;
import org.bukkit.event.entity.LingeringPotionSplashEvent;
import org.bukkit.event.inventory.BrewEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.uhc.match.UhcMatch;
import us.jcedeno.nexus.uhc.match.UhcStage;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Server-thread enforcement of lobby, combat and world rules. */
public final class MatchRules implements Listener {
    private final UhcMatch match;
    /** Wires rule enforcement to the match. */
    public MatchRules(UhcMatch match) { this.match = match; }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (!match.frozen(event.getPlayer()) || event.getTo() == null || !event.hasChangedPosition()) return;
        var from = event.getFrom().clone();
        from.setYaw(event.getTo().getYaw());
        from.setPitch(event.getTo().getPitch());
        event.setTo(from);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void protect(EntityDamageEvent event) {
        Player attacker = attacker(event);
        if (event.getEntity() instanceof Player target) {
            if (match.practicing(target)) {
                if (attacker != null && !match.practicing(attacker)) event.setCancelled(true);
                return;
            }
            if (!match.playing(target) || match.frozen(target) || !canAttack(attacker, target.getUniqueId())) {
                event.setCancelled(true);
            }
        } else {
            UUID owner = match.bodies().owner(event.getEntity().getUniqueId());
            if (owner != null && (!match.started() || !canAttack(attacker, owner))) event.setCancelled(true);
        }
    }

    private boolean canAttack(Player attacker, UUID victim) {
        if (attacker == null) return true;
        if (!match.playing(attacker) || match.frozen(attacker)) return false;
        if (attacker.getUniqueId().equals(victim)) return true;
        if (!match.pvpEnabled()) return false;
        return match.session().teams().friendlyFire() || match.session().teams().teamOf(attacker.getUniqueId())
                .map(team -> !team.members().contains(victim)).orElse(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!match.started()) return;
        Entity entity = event.getEntity();
        UUID victim = entity instanceof Player player ? player.getUniqueId() : match.bodies().owner(entity.getUniqueId());
        if (victim != null) {
            Player attacker = attacker(event);
            match.session().damage(victim, attacker == null ? null : attacker.getUniqueId(), event.getFinalDamage());
        }
    }

    /** Resolves direct and indirect player damage consistently for scenarios and match credit. */
    public static Player attacker(EntityDamageEvent event) {
        Entity source = event.getDamageSource().getCausingEntity();
        if (source instanceof Player player) return player;
        if (source instanceof Tameable pet && pet.getOwner() instanceof Player player) return player;
        if (source instanceof org.bukkit.entity.TNTPrimed tnt && tnt.getSource() instanceof Player player) return player;
        return null;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        Player player = event.getEntity();
        event.deathMessage(null);
        event.setShowDeathMessages(false);
        if (match.playing(player)) {
            if (event.getKeepInventory()) {
                var newDrops = new java.util.ArrayList<ItemStack>();
                match.death(player, newDrops, true);
                event.getDrops().addAll(newDrops);
            } else {
                match.death(player, event.getDrops(), false);
            }
        } else {
            event.getDrops().clear();
            event.setDroppedExp(0);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void bodyDeath(EntityDeathEvent event) {
        UUID owner = match.bodies().owner(event.getEntity().getUniqueId());
        if (owner == null) return;
        event.getDrops().clear();
        event.setDroppedExp(0);
        match.bodyDeath(owner, event.getEntity().getLocation());
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        if (match.started()) event.setRespawnLocation(match.worlds().center());
        else event.setRespawnLocation(match.lobbySpawn());
        match.plugin().getServer().getScheduler().runTask(match.plugin(), () -> match.respawned(event.getPlayer()));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void portal(PlayerPortalEvent event) {
        Player player = event.getPlayer();
        if (!match.playing(player) || match.frozen(player) || match.stage() == UhcStage.DEATHMATCH) {
            event.setCancelled(true);
            return;
        }
        var worlds = match.worlds();
        var from = event.getFrom();
        boolean returning = from.getWorld() != worlds.overworld();
        if (event.getCause() == TeleportCause.NETHER_PORTAL && (worlds.netherOpen() || returning)) {
            var target = returning ? worlds.overworld() : worlds.get(World.Environment.NETHER);
            double scale = returning ? 8 : .125;
            double radius = Math.max(0, target.getWorldBorder().getSize() / 2 - 2);
            var to = from.clone();
            to.setWorld(target);
            to.setX(Math.clamp(from.getX() * scale, -radius, radius));
            to.setZ(Math.clamp(from.getZ() * scale, -radius, radius));
            to.setY(Math.clamp(from.getY(), target.getMinHeight() + 5, target.getMaxHeight() - 8));
            event.setTo(to);
            event.setSearchRadius((int) Math.min(32, radius));
            event.setCreationRadius((int) Math.min(16, radius));
        } else if (event.getCause() == TeleportCause.END_PORTAL && worlds.get(World.Environment.THE_END) != null) {
            var target = returning ? worlds.center() : worlds.get(World.Environment.THE_END).getSpawnLocation();
            event.setTo(target);
        } else {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        if (!match.playing(event.getPlayer()) || match.frozen(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        Player player = event.getPlayer();
        if (!match.playing(player) || match.frozen(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void dropItems(BlockDropItemEvent event) {
        if (!match.playing(event.getPlayer()) || !match.matchWorld(event.getBlock().getWorld())) return;
        Material block = event.getBlockState().getType();
        if (Tag.LEAVES.isTagged(block)) {
            event.getItems().removeIf(item -> item.getItemStack().getType() == Material.APPLE);
            var tool = event.getPlayer().getInventory().getItemInMainHand();
            if (tool.getType() != Material.SHEARS && !tool.containsEnchantment(org.bukkit.enchantments.Enchantment.SILK_TOUCH)
                    && roll(match.rules().number(APPLES))) {
                event.getBlock().getWorld().dropItemNaturally(event.getBlock().getLocation(), ItemStack.of(Material.APPLE));
            }
        } else if (block == Material.GRAVEL && !event.getItems().isEmpty()) {
            var tool = event.getPlayer().getInventory().getItemInMainHand();
            if (tool.containsEnchantment(org.bukkit.enchantments.Enchantment.SILK_TOUCH)) return;
            event.getItems().getFirst().setItemStack(ItemStack.of(roll(match.rules().number(FLINT)) ? Material.FLINT : Material.GRAVEL));
        }
    }

    private static boolean roll(int percent) { return ThreadLocalRandom.current().nextInt(100) < percent; }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (match.frozen(player) || (!match.playing(player) && !match.practicing(player))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && (!match.playing(player) || match.frozen(player))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void hunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && !match.playing(player) && !match.practicing(player)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (!match.playing(event.getPlayer()) || match.frozen(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void mount(EntityMountEvent event) {
        if (event.getEntity() instanceof Player player && event.getMount() instanceof AbstractHorse
                && (!match.playing(player) || !match.rules().enabled(HORSES))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void effects(EntityPotionEffectEvent event) {
        if (!(event.getEntity() instanceof Player player) || !match.playing(player) || event.getNewEffect() == null) return;
        var type = event.getModifiedType();
        if ((type == PotionEffectType.STRENGTH && !match.rules().enabled(STRENGTH))
                || (type == PotionEffectType.ABSORPTION && !match.rules().enabled(ABSORPTION))) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        if (match.frozen(event.getPlayer()) || (match.playing(event.getPlayer())
                && event.getItem().getType() == Material.POTION && !match.rules().enabled(POTIONS))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void brew(BrewEvent event) {
        if (match.started() && match.worlds().owns(event.getBlock().getWorld()) && !match.rules().enabled(POTIONS)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void splash(PotionSplashEvent event) {
        if (!match.started() || !match.worlds().owns(event.getEntity().getWorld())) return;
        if (!match.rules().enabled(POTIONS)) {
            event.setCancelled(true);
        } else if (event.getEntity().getShooter() instanceof Player attacker) {
            event.getAffectedEntities().stream().filter(Player.class::isInstance).map(Player.class::cast)
                    .filter(target -> !canAttack(attacker, target.getUniqueId())).forEach(target -> event.setIntensity(target, 0));
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void linger(LingeringPotionSplashEvent event) {
        if (match.started() && match.worlds().owns(event.getEntity().getWorld())
                && (!match.rules().enabled(POTIONS) || !match.pvpEnabled())) event.setCancelled(true);
    }
}
