package us.jcedeno.nexus.skyblock;

import com.destroystokyo.paper.event.entity.EntityAddToWorldEvent;
import com.destroystokyo.paper.event.entity.EntityRemoveFromWorldEvent;
import io.papermc.paper.event.entity.EntityMoveEvent;
import io.papermc.paper.event.inventory.PrepareHopperTransferEvent;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.BlockState;
import org.bukkit.block.data.Directional;
import org.bukkit.entity.Breeze;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.minecart.HopperMinecart;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockDispenseEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFadeEvent;
import org.bukkit.event.block.BlockFertilizeEvent;
import org.bukkit.event.block.BlockFormEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockMultiPlaceEvent;
import org.bukkit.event.block.BlockPistonExtendEvent;
import org.bukkit.event.block.BlockPistonRetractEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.BlockSpreadEvent;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.block.LeavesDecayEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityInteractEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.EntityPlaceEvent;
import org.bukkit.event.entity.EntitySpawnEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.hanging.HangingBreakByEntityEvent;
import org.bukkit.event.hanging.HangingBreakEvent;
import org.bukkit.event.hanging.HangingPlaceEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryMoveItemEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryPickupItemEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerPortalEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.StructureGrowEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;

final class RealmProtection implements Listener {
    private final SkyBlockRealm realm;
    private final Map<UUID, SkyBlockRealm.Zone> tracked = new HashMap<>();
    private final Map<SkyBlockRealm.Zone, Integer> population = new HashMap<>();

    RealmProtection(SkyBlockRealm realm) {
        this.realm = realm;
    }

    @EventHandler
    void load(ChunkLoadEvent event) {
        realm.loaded(event.getChunk());
    }

    @EventHandler
    void join(PlayerJoinEvent event) {
        realm.join(event.getPlayer());
    }

    @EventHandler
    void quit(PlayerQuitEvent event) {
        realm.quit(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void move(PlayerMoveEvent event) {
        if (!event.hasChangedBlock()) return;
        var player = event.getPlayer();
        var from = event.getFrom();
        var to = event.getTo();
        if (realm.items.locked(player) || !realm.ready()) {
            event.setCancelled(true);
            return;
        }
        if (!realm.admitted(player, to) || !sameZone(from, to)) {
            event.setCancelled(true);
            if (!realm.travelling(player) && (!realm.admitted(player, from)
                || realm.terrain.owns(to) && to.getY() < realm.terrain.world.getMinHeight() + 8)) {
                var island = realm.island(player.getUniqueId());
                if (island == null) realm.lobby(player);
                else realm.home(player, island);
            }
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void teleport(PlayerTeleportEvent event) {
        if (realm.items.locked(event.getPlayer()) || !realm.admitted(event.getPlayer(), event.getTo())) {
            event.setCancelled(true);
            return;
        }
        if (event.getCause() != PlayerTeleportEvent.TeleportCause.PLUGIN
            && event.getCause() != PlayerTeleportEvent.TeleportCause.COMMAND
            && !sameZone(event.getFrom(), event.getTo())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void portal(PlayerPortalEvent event) {
        event.setCancelled(true);
    }

    @EventHandler
    void respawn(PlayerRespawnEvent event) {
        if (realm.ready()) event.setRespawnLocation(realm.terrain.location(realm.terrain.home(0)));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void place(BlockPlaceEvent event) {
        Player player = event.getPlayer();
        Block block = event.getBlockPlaced();
        Island island = editable(player, block);
        if (island == null) {
            event.setCancelled(true);
            return;
        }
        if (event instanceof BlockMultiPlaceEvent multi && multi.getReplacedBlockStates().stream()
            .anyMatch(state -> realm.mutable(state.getBlock()) != island)) {
            event.setCancelled(true);
            return;
        }
        var type = block.getType();
        if (device(type) && realm.lagging()) {
            event.setCancelled(true);
            realm.send(player, "lag");
        } else if (device(type) && !island.devices.contains(deviceKey(type, block))
            && deviceCount(island, type) >= (type == Material.HOPPER ? realm.config.hoppers() : realm.config.crafters())) {
            event.setCancelled(true);
            realm.send(player, "device-limit");
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void placed(BlockPlaceEvent event) {
        Block block = event.getBlockPlaced();
        Island island = realm.mutable(block);
        if (island == null) return;
        var type = block.getType();
        if (device(type)) island.devices.add(deviceKey(type, block));
        if (event instanceof BlockMultiPlaceEvent multi) {
            multi.getReplacedBlockStates().forEach(state -> realm.mark(island, state.getBlock(), event.getPlayer().getUniqueId()));
            realm.placed(island, event.getPlayer(), multi.getReplacedBlockStates().size());
        } else {
            realm.mark(island, block, event.getPlayer().getUniqueId());
            realm.placed(island, event.getPlayer(), 1);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void blockBreak(BlockBreakEvent event) {
        if (editable(event.getPlayer(), event.getBlock()) == null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void broken(BlockBreakEvent event) {
        Block block = event.getBlock();
        Island island = realm.mutable(block);
        if (island == null) return;
        if (device(block.getType())) {
            island.devices.remove(deviceKey(block.getType(), block));
            realm.changed();
        }
        realm.mark(island, block, event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGH)
    void interact(PlayerInteractEvent event) {
        Player player = event.getPlayer();
        if (realm.items.locked(player) || !realm.admitted(player, player.getLocation())) {
            event.setCancelled(true);
            return;
        }
        Block clicked = event.getClickedBlock();
        if (clicked == null) return;
        var zone = realm.zone(clicked.getLocation());
        if (zone != null && zone.trial() && sameZone(player.getLocation(), clicked.getLocation())
            && clicked.getType() == Material.VAULT) {
            event.setCancelled(true);
            if (event.getHand() == EquipmentSlot.HAND && event.getAction() == Action.RIGHT_CLICK_BLOCK) {
                realm.trials.vault(player, realm.island(zone.slot()), clicked.getLocation().add(.5, .5, .5));
            }
            return;
        }
        if (editable(player, clicked) == null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void entityInteract(PlayerInteractEntityEvent event) {
        if (!canUse(event.getPlayer(), event.getRightClicked().getLocation())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void armorStand(PlayerArmorStandManipulateEvent event) {
        if (!canUse(event.getPlayer(), event.getRightClicked().getLocation())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void empty(PlayerBucketEmptyEvent event) {
        bucket(event);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void fill(PlayerBucketFillEvent event) {
        bucket(event);
    }

    private void bucket(PlayerBucketEvent event) {
        var island = editable(event.getPlayer(), event.getBlock());
        if (island == null) event.setCancelled(true);
        else realm.mark(island, event.getBlock(), event.getPlayer().getUniqueId());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void flow(BlockFromToEvent event) {
        if (event.getBlock().getType() == Material.DRAGON_EGG) {
            event.setCancelled(true);
            return;
        }
        var from = realm.mutable(event.getBlock());
        var to = realm.mutable(event.getToBlock());
        if (from == null || from != to || device(event.getToBlock().getType())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void formed(BlockFormEvent event) {
        mark(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void form(BlockFormEvent event) {
        if (realm.mutable(event.getBlock()) == null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void spread(BlockSpreadEvent event) {
        var island = realm.mutable(event.getBlock());
        if (island == null || realm.mutable(event.getSource()) != island) event.setCancelled(true);
        else realm.mark(island, event.getBlock(), null);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void grow(BlockGrowEvent event) {
        if (realm.mutable(event.getBlock()) == null) event.setCancelled(true);
        else mark(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void fade(BlockFadeEvent event) {
        if (realm.mutable(event.getBlock()) == null) event.setCancelled(true);
        else mark(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void leaves(LeavesDecayEvent event) {
        if (realm.mutable(event.getBlock()) == null) event.setCancelled(true);
        else mark(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void fertilize(BlockFertilizeEvent event) {
        var island = realm.mutable(event.getBlock());
        if (island == null || !inside(island, event.getBlocks())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void tree(StructureGrowEvent event) {
        var origin = event.getLocation().getBlock();
        var island = realm.mutable(origin);
        if (island == null || !inside(island, event.getBlocks())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void burn(BlockBurnEvent event) {
        if (realm.mutable(event.getBlock()) == null) event.setCancelled(true);
        else mark(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void ignite(BlockIgniteEvent event) {
        var island = realm.mutable(event.getBlock());
        if (island == null || event.getPlayer() != null && editable(event.getPlayer(), event.getBlock()) != island) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void extend(BlockPistonExtendEvent event) {
        if (!piston(event.getBlock(), event.getDirection(), event.getBlocks(), true)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void retract(BlockPistonRetractEvent event) {
        if (!piston(event.getBlock(), event.getDirection(), event.getBlocks(), false)) event.setCancelled(true);
    }

    private boolean piston(Block base, BlockFace direction, java.util.List<Block> blocks, boolean extending) {
        Island island = realm.mutable(base);
        if (island == null || realm.lagging()
            || extending && !loadedMutable(base, direction, island)) return false;
        for (Block block : blocks) {
            if (realm.mutable(block) != island || !loadedMutable(block, direction, island)) return false;
        }
        for (Block block : blocks) {
            realm.mark(island, block, null);
            realm.mark(island, block.getRelative(direction), null);
        }
        return true;
    }

    private boolean loadedMutable(Block block, BlockFace direction, Island island) {
        int y = block.getY() + direction.getModY();
        return y >= realm.terrain.world.getMinHeight() && y < realm.terrain.world.getMaxHeight()
            && loadedRelative(block, direction) && realm.mutable(block.getRelative(direction)) == island;
    }

    private boolean loadedRelative(Block block, BlockFace direction) {
        return block.getWorld().isChunkLoaded((block.getX() + direction.getModX()) >> 4,
            (block.getZ() + direction.getModZ()) >> 4);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void dispense(BlockDispenseEvent event) {
        Block block = event.getBlock();
        Island island = realm.mutable(block);
        if (island == null || realm.lagging() || !(block.getBlockData() instanceof Directional facing)
            || !loadedMutable(block, facing.getFacing(), island)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void craft(CrafterCraftEvent event) {
        Island island = realm.mutable(event.getBlock());
        if (island == null || realm.lagging() || !(event.getBlock().getBlockData() instanceof org.bukkit.block.data.type.Crafter crafter)
            || !loadedMutable(event.getBlock(), front(crafter), island)) event.setCancelled(true);
    }

    private static BlockFace front(org.bukkit.block.data.type.Crafter crafter) {
        // Paper's orientation names put the output face before the top face.
        String orientation = crafter.getOrientation().name();
        return BlockFace.valueOf(orientation.substring(0, orientation.indexOf('_')));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void explode(EntityExplodeEvent event) {
        event.blockList().clear();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void explode(BlockExplodeEvent event) {
        event.blockList().clear();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void entityChange(EntityChangeBlockEvent event) {
        if (realm.mutable(event.getBlock()) == null || !(event.getEntity() instanceof org.bukkit.entity.FallingBlock)
            || !sameZone(event.getEntity().getLocation(), event.getBlock().getLocation())) event.setCancelled(true);
        else mark(event.getBlock());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void entityPhysical(EntityInteractEvent event) {
        var zone = realm.zone(event.getEntity().getLocation());
        if (zone == null || zone.trial() || realm.mutable(event.getBlock()) == null
            || !sameZone(event.getEntity().getLocation(), event.getBlock().getLocation())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void placeEntity(EntityPlaceEvent event) {
        var player = event.getPlayer();
        if (player != null && !canUse(player, event.getEntity().getLocation())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void hang(HangingPlaceEvent event) {
        if (event.getPlayer() == null || !canUse(event.getPlayer(), event.getEntity().getLocation())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void unhang(HangingBreakEvent event) {
        if (event instanceof HangingBreakByEntityEvent broken) {
            Player actor = source(broken.getRemover());
            if (actor == null || !canUse(actor, event.getEntity().getLocation())) event.setCancelled(true);
        } else if (event.getCause() != HangingBreakEvent.RemoveCause.PHYSICS
            && event.getCause() != HangingBreakEvent.RemoveCause.OBSTRUCTION) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void inventory(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        var at = event.getInventory().getLocation();
        if (realm.items.locked(player) || at != null && !canUse(player, at)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void click(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && lockedOrForeign(player, event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void drag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && lockedOrForeign(player, event.getView().getTopInventory())) {
            event.setCancelled(true);
        }
    }

    private boolean lockedOrForeign(Player player, Inventory inventory) {
        var at = inventory.getLocation();
        return realm.items.locked(player) || at != null && !canUse(player, at);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void moveInventory(InventoryMoveItemEvent event) {
        if (!transfer(event.getSource(), event.getDestination())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    void prepareTransfer(PrepareHopperTransferEvent event) {
        if (transfer(event.getSource(), event.getDestination())) return;
        for (int slot = 0; slot < event.getSource().getSize(); slot++) event.setSlotAllowed(slot, false);
    }

    private boolean transfer(Inventory from, Inventory to) {
        var location = from.getLocation();
        var destination = to.getLocation();
        if (location == null || destination == null || realm.lagging()) return false;
        var zone = realm.zone(location);
        return zone != null && zone.slot() != 0 && !zone.trial() && zone.equals(realm.zone(destination));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void hopperPickup(InventoryPickupItemEvent event) {
        var at = event.getInventory().getLocation();
        if (at == null || realm.lagging() || !sameZone(at, event.getItem().getLocation())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && !canUse(player, event.getItem().getLocation())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void drop(PlayerDropItemEvent event) {
        var at = event.getPlayer().getLocation();
        if (!canUse(event.getPlayer(), at) || full(realm.zone(at))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void swap(PlayerSwapHandItemsEvent event) {
        if (realm.items.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void consume(PlayerItemConsumeEvent event) {
        if (realm.items.locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void command(PlayerCommandPreprocessEvent event) {
        if (!realm.items.locked(event.getPlayer())) return;
        event.setCancelled(true);
        realm.send(event.getPlayer(), "saving");
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void spawn(EntitySpawnEvent event) {
        if (!realm.terrain.owns(event.getLocation())) return;
        var entity = event.getEntity();
        var zone = realm.zone(event.getLocation());
        var island = zone == null ? null : realm.island(zone.slot());
        if (island == null || entity instanceof HopperMinecart || full(zone)) {
            event.setCancelled(true);
        } else if (entity instanceof org.bukkit.entity.LivingEntity && realm.lagging()) {
            event.setCancelled(true);
        } else if (entity instanceof org.bukkit.entity.Mob) {
            boolean trialMob = entity instanceof Breeze breeze && realm.trials.trialMob(breeze);
            if (zone.trial() ? !trialMob : !island.mobs || trialMob) event.setCancelled(true);
        }
    }

    @EventHandler
    void added(EntityAddToWorldEvent event) {
        var entity = event.getEntity();
        if (entity instanceof Player || !realm.terrain.owns(entity.getLocation())) return;
        if (entity instanceof Breeze breeze) realm.trials.track(breeze);
        track(entity.getUniqueId(), realm.zone(entity.getLocation()));
    }

    @EventHandler
    void removed(EntityRemoveFromWorldEvent event) {
        if (event.getEntity() instanceof Breeze breeze) realm.trials.untrack(breeze);
        track(event.getEntity().getUniqueId(), null);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void entityMove(EntityMoveEvent event) {
        if (!realm.terrain.owns(event.getFrom())) return;
        if (!sameZone(event.getFrom(), event.getTo())) event.setCancelled(true);
    }

    private void track(UUID id, SkyBlockRealm.Zone next) {
        var previous = tracked.remove(id);
        if (previous != null) population.computeIfPresent(previous, (zone, count) -> count == 1 ? null : count - 1);
        if (next == null || next.slot() == 0) return;
        tracked.put(id, next);
        population.merge(next, 1, Integer::sum);
    }

    private boolean full(SkyBlockRealm.Zone zone) {
        return zone != null && population.getOrDefault(zone, 0) >= realm.config.entities();
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void damage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player player
            && (realm.items.locked(player) || !realm.admitted(player, player.getLocation()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void combat(EntityDamageByEntityEvent event) {
        var at = event.getEntity().getLocation();
        Player actor = source(event.getDamager());
        if (actor != null && actor == event.getEntity()) return; // Preserve self-propelled wind-charge movement.
        if (actor != null && !canFight(actor, at)) {
            event.setCancelled(true);
        } else if (actor != null && event.getEntity() instanceof Player victim) {
            var zone = realm.zone(at);
            var island = zone == null ? null : realm.island(zone.slot());
            if (island == null || zone.trial() || !island.pvp || !island.role(victim.getUniqueId()).builds()) {
                event.setCancelled(true);
            }
        } else if (actor == null && !sameZone(event.getDamager().getLocation(), at)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void launch(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (projectile.getShooter() instanceof Player player && !canFight(player, projectile.getLocation())) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void launched(ProjectileLaunchEvent event) {
        if (event.getEntity().getShooter() instanceof Player player) realm.api.cosmetics().projectile(player, event.getEntity());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    void hit(ProjectileHitEvent event) {
        var projectile = event.getEntity();
        if (!(projectile.getShooter() instanceof Player player)) return;
        var at = event.getHitBlock() == null
            ? event.getHitEntity() == null ? projectile.getLocation() : event.getHitEntity().getLocation()
            : event.getHitBlock().getLocation();
        if (!canFight(player, at)) {
            event.setCancelled(true);
            projectile.remove();
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    void death(EntityDeathEvent event) {
        if (event.getEntity() instanceof Breeze breeze) realm.trials.killed(event, breeze);
    }

    @EventHandler
    void playerDeath(PlayerDeathEvent event) {
        var victim = event.getEntity();
        var at = victim.getLocation();
        realm.api.cosmetics().death(victim, at);
        if (victim.getKiller() != null) realm.api.cosmetics().kill(victim.getKiller(), victim, at, false);
    }

    private boolean inside(Island island, java.util.List<BlockState> blocks) {
        if (blocks.stream().anyMatch(state -> realm.mutable(state.getBlock()) != island)) return false;
        blocks.forEach(state -> realm.mark(island, state.getBlock(), null));
        return true;
    }

    private void mark(Block block) {
        Island island = realm.mutable(block);
        if (island != null) realm.mark(island, block, null);
    }

    private Island editable(Player player, Block block) {
        var island = realm.mutable(block);
        return island != null && realm.buildIsland(player, player.getLocation()) == island ? island : null;
    }

    private boolean canUse(Player player, Location target) {
        var island = realm.buildIsland(player, target);
        return island != null && island == realm.buildIsland(player, player.getLocation());
    }

    private boolean canFight(Player player, Location target) {
        if (realm.items.locked(player) || !sameZone(player.getLocation(), target)) return false;
        var zone = realm.zone(target);
        return zone.trial() ? realm.admitted(player, target) : canUse(player, target);
    }

    private boolean sameZone(Location first, Location second) {
        var a = realm.zone(first);
        return a != null && Objects.equals(a, realm.zone(second));
    }

    private static Player source(Entity entity) {
        if (entity instanceof Player player) return player;
        return entity instanceof Projectile projectile && projectile.getShooter() instanceof Player player ? player : null;
    }

    private static boolean device(Material type) {
        return type == Material.HOPPER || type == Material.CRAFTER;
    }

    private static String deviceKey(Material type, Block block) {
        return RealmWorld.deviceKey(type, block.getX(), block.getY(), block.getZ());
    }

    private static long deviceCount(Island island, Material type) {
        return island.devices.stream().filter(key -> key.contains("/" + type.name() + ":")).count();
    }
}
