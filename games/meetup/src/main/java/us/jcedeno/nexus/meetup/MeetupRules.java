package us.jcedeno.nexus.meetup;

import us.jcedeno.nexus.game.GameSettings;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.game.event.GameEndEvent;
import us.jcedeno.nexus.core.NexusApi;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.logging.Level;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Barrel;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityCombustEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPotionEffectEvent;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffectType;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import us.jcedeno.nexus.game.event.ParticipantJoinEvent;
import us.jcedeno.nexus.proto.v1.GameState;

/** Applies arena restrictions and scenario behavior at the Paper event boundary. */
final class MeetupRules implements Listener {
    private final MeetupMatch match;
    private final Set<Block> graves = new HashSet<>();

    MeetupRules(MeetupMatch match) { this.match = match; }

    @EventHandler
    public void admit(ParticipantJoinEvent event) {
        if (event.session() == match.session) match.admitted(event.participant());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (match.session.spectators().isSpectator(player)) {
            match.sidebar(player);
            if (!match.inLobby()) match.watch(player, match.arena.center());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) {
        match.departed(event.getPlayer());
    }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) {
        if (event.session() == match.session) match.eliminated(event.participant(), event.killer().orElse(null));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) return;
        if (!match.fighting(victim)) {
            event.setCancelled(true);
            return;
        }
        if (match.scenario() == Scenario.FIRELESS && fireDamage(event.getCause())) {
            victim.setFireTicks(0);
            event.setCancelled(true);
            return;
        }
        if (!(event instanceof EntityDamageByEntityEvent)
                || !(event.getDamageSource().getCausingEntity() instanceof Player attacker)
                || attacker.equals(victim)) return;
        if (!match.fighting(attacker) || (match.allied(attacker, victim) && !match.session.teams().friendlyFire())) {
            event.setCancelled(true);
            return;
        }
        if (match.scenario() == Scenario.NO_CLEAN) {
            match.forfeitProtection(attacker);
            if (match.protectedByNoClean(victim)) event.setCancelled(true);
        }
    }

    private static boolean fireDamage(DamageCause cause) {
        return switch (cause) {
            case FIRE, FIRE_TICK, LAVA, HOT_FLOOR -> true;
            default -> false;
        };
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!match.fighting(event.getEntity())) return;
        event.deathMessage(null);
        if (match.scenario() == Scenario.TIME_BOMB && !event.getKeepInventory()) createGrave(event);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void recordDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (match.fighting(player)) {
            match.session.participant(player.getUniqueId()).ifPresent(participant -> match.session.eliminate(participant,
                event.getDamageSource().getCausingEntity() instanceof Player attacker && attacker != player
                    ? EliminationCause.KILLED : EliminationCause.ENVIRONMENT));
        }
    }

    @EventHandler
    public void respawn(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        if (!match.inLobby() && match.session.spectators().isSpectator(player)) {
            event.setRespawnLocation(match.arena.center());
            Bukkit.getScheduler().runTask(match.plugin, () -> {
                if (player.isOnline()) match.session.spectators().makeSpectator(player);
            });
        }
    }

    private void createGrave(PlayerDeathEvent event) {
        Block root = event.getEntity().getLocation().getBlock();
        Block target = null;
        for (int y = 0; y <= 1 && target == null; y++) {
            for (int x = -1; x <= 1 && target == null; x++) {
                for (int z = -1; z <= 1; z++) {
                    Block candidate = root.getRelative(x, y, z);
                    if (candidate.getY() < candidate.getWorld().getMaxHeight()
                            && candidate.getWorld().isChunkLoaded(candidate.getX() >> 4, candidate.getZ() >> 4)
                            && candidate.getType().isAir() && candidate.getRelative(0, -1, 0).getType().isSolid()) {
                        target = candidate;
                        break;
                    }
                }
            }
        }
        if (target == null) return;
        target.setType(Material.BARREL);
        if (!(target.getState() instanceof Barrel barrel)) return;
        var drops = event.getDrops();
        var overflow = barrel.getInventory().addItem(drops.stream().map(ItemStack::clone).toArray(ItemStack[]::new));
        drops.clear();
        drops.addAll(overflow.values());
        graves.add(target);
        int fuse = match.settings.timeBomb();
        for (Player viewer : target.getWorld().getPlayers()) {
            match.send(viewer, "meetup.time-bomb", Placeholder.unparsed("name", event.getEntity().getName()),
                Placeholder.unparsed("seconds", Integer.toString(fuse)));
        }
        Block grave = target;
        Bukkit.getScheduler().runTaskLater(match.plugin, () -> detonate(grave), fuse * 20L);
    }

    private void detonate(Block grave) {
        if (!graves.contains(grave) || match.session.state() == GameState.GAME_STATE_ENDING) return;
        var location = grave.getLocation().add(.5, .5, .5);
        grave.getWorld().getChunkAtAsync(location).thenRun(() -> {
            if (!graves.remove(grave) || match.session.state() == GameState.GAME_STATE_ENDING) return;
            if (grave.getState() instanceof Barrel barrel) {
                barrel.getInventory().clear();
                grave.setType(Material.AIR);
                grave.getWorld().createExplosion(location, 4f, false, true);
            }
        }).exceptionally(error -> {
            match.plugin.getLogger().log(Level.WARNING, "Could not detonate a Meetup loot barrel", error);
            return null;
        });
    }

    @EventHandler(ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (!match.frozen() || !match.entrant(event.getPlayer()) || !event.hasChangedPosition()) return;
        var origin = event.getFrom().clone();
        origin.setYaw(event.getTo().getYaw());
        origin.setPitch(event.getTo().getPitch());
        event.setTo(origin);
    }

    @EventHandler(ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        if (match.frozen() && match.entrant(event.getPlayer())
                && event.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN) event.setCancelled(true);
        if (event.getFrom().getWorld().equals(match.arena.world())
                && !event.getTo().getWorld().equals(match.arena.world())) event.setCancelled(true);
    }

    @EventHandler public void portal(PlayerPortalEvent event) { event.setCancelled(true); }

    @EventHandler public void hunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && !match.fighting(player)) event.setCancelled(true);
    }

    @EventHandler public void place(BlockPlaceEvent event) {
        if (!match.fighting(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler public void breakBlock(BlockBreakEvent event) {
        if (!match.fighting(event.getPlayer()) || graves.contains(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler public void entityExplosion(EntityExplodeEvent event) { event.blockList().removeIf(graves::contains); }
    @EventHandler public void blockExplosion(BlockExplodeEvent event) { event.blockList().removeIf(graves::contains); }

    @EventHandler public void drop(PlayerDropItemEvent event) {
        if (!match.fighting(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player &&
                (!match.fighting(player) || forbidden(event.getItem().getItemStack().getType()))) event.setCancelled(true);
    }

    @EventHandler public void inventory(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && !match.fighting(player)
                && event.getView().getTopInventory().getType() == InventoryType.CRAFTING) event.setCancelled(true);
    }

    @EventHandler public void drag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && !match.fighting(player)
                && event.getView().getTopInventory().getType() == InventoryType.CRAFTING) event.setCancelled(true);
    }

    @EventHandler public void swap(PlayerSwapHandItemsEvent event) {
        if (!match.fighting(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler
    public void emptyBucket(PlayerBucketEmptyEvent event) {
        if (!match.fighting(event.getPlayer()) || forbidden(event.getBucket())) event.setCancelled(true);
    }

    @EventHandler
    public void fillBucket(PlayerBucketFillEvent event) {
        if (!match.fighting(event.getPlayer()) || forbidden(event.getItemStack().getType())) event.setCancelled(true);
    }

    @EventHandler
    public void shoot(EntityShootBowEvent event) {
        if (event.getEntity() instanceof Player player && (!match.fighting(player) || match.scenario() == Scenario.BOWLESS)) {
            event.setCancelled(true);
        }
    }

    @EventHandler public void fish(PlayerFishEvent event) {
        if (!match.fighting(event.getPlayer()) || match.scenario() == Scenario.RODLESS) event.setCancelled(true);
    }

    @EventHandler public void ignite(BlockIgniteEvent event) {
        if (match.scenario() == Scenario.FIRELESS && event.getBlock().getWorld().equals(match.arena.world())) {
            event.setCancelled(true);
        }
    }

    @EventHandler public void combust(EntityCombustEvent event) {
        if (event.getEntity() instanceof Player player && player.getWorld().equals(match.arena.world())
                && match.scenario() == Scenario.FIRELESS) event.setCancelled(true);
    }

    @EventHandler public void absorption(EntityPotionEffectEvent event) {
        if (match.scenario() == Scenario.ABSORPTIONLESS && event.getEntity() instanceof Player
                && event.getNewEffect() != null && event.getModifiedType().equals(PotionEffectType.ABSORPTION)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (!match.fighting(player)) {
            event.setCancelled(true);
            return;
        }
        ItemStack item = event.getItem();
        if (item == null) return;
        if (forbidden(item.getType())) {
            event.setCancelled(true);
        } else if (match.scenario() == Scenario.SOUP && item.getType() == Material.MUSHROOM_STEW
                && event.getAction().isRightClick() && event.getHand() != null
                && event.useItemInHand() != Event.Result.DENY) {
            event.setCancelled(true);
            var health = player.getAttribute(Attribute.MAX_HEALTH);
            if (health != null && player.getHealth() < health.getValue()) {
                player.setHealth(Math.min(player.getHealth() + match.settings.soupHeal(), health.getValue()));
                player.getInventory().setItem(event.getHand(), ItemStack.of(Material.BOWL));
            }
        }
    }

    private boolean forbidden(Material item) {
        return match.scenario() != null && match.scenario().blocks(item);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void projectileCosmetic(ProjectileLaunchEvent event) {
        if (event.getEntity().getShooter() instanceof Player player && match.fighting(player)) {
            NexusApi.get().cosmetics().projectile(player, event.getEntity());
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void eliminationCosmetic(ParticipantEliminatedEvent event) {
        if (event.session() != match.session || event.cause() == EliminationCause.DISQUALIFIED
                || event.cause() == EliminationCause.DISCONNECTED) return;
        event.participant().player().ifPresent(victim -> {
            var at = victim.getLocation();
            var cosmetics = NexusApi.get().cosmetics();
            cosmetics.death(victim, at);
            event.killer().flatMap(Participant::player)
                .ifPresent(killer -> cosmetics.kill(killer, victim, at, true));
        });
    }

    @EventHandler
    public void victoryCosmetic(GameEndEvent event) {
        if (event.session() != match.session || event.winners().isEmpty()) return;
        var online = event.winners().stream().flatMap(winner -> winner.player().stream()).toList();
        if (!online.isEmpty()) {
            var duration = Duration.ofSeconds(GameSettings.of(match.session).integer("game.recycle-seconds", 15, 0, 3600));
            NexusApi.get().cosmetics().victory(online, duration);
        }
    }
}
