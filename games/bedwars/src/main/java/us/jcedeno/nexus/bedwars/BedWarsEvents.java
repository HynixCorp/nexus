package us.jcedeno.nexus.bedwars;

import static net.kyori.adventure.text.minimessage.tag.resolver.Placeholder.component;
import static us.jcedeno.nexus.bedwars.ShopCatalog.Kind;

import io.papermc.paper.event.entity.EntityPushedByEntityAttackEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import com.destroystokyo.paper.event.player.PlayerPostRespawnEvent;
import java.util.List;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.entity.TNTPrimed;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockBurnEvent;
import org.bukkit.event.block.BlockDispenseLootEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockFromToEvent;
import org.bukkit.event.block.BlockIgniteEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.block.VaultDisplayItemEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.ItemMergeEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerEggThrowEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import us.jcedeno.nexus.game.GameSession.EliminationCause;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;

/** Paper event adapter for combat, respawn, island protection and shop interaction. */
final class BedWarsEvents implements Listener {
    private final BedWarsMatch match;

    BedWarsEvents(BedWarsMatch match) { this.match = match; }

    @EventHandler(priority = EventPriority.MONITOR)
    public void join(PlayerJoinEvent event) { match.joined(event.getPlayer(), false); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void quit(PlayerQuitEvent event) { match.quit(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        Player player = event.getEntity();
        if (!match.fighter(player)) return;
        event.setShowDeathMessages(false);
        event.setKeepInventory(false);
        event.setKeepLevel(false);
        event.setDroppedExp(0);
        event.getDrops().removeIf(match.gear::bound);
        match.death(player, attacker(event.getDamageSource().getCausingEntity()) != null
            ? EliminationCause.KILLED : EliminationCause.ENVIRONMENT);
    }

    @EventHandler
    public void eliminated(ParticipantEliminatedEvent event) { match.eliminated(event); }

    @EventHandler(priority = EventPriority.HIGH)
    public void respawn(PlayerRespawnEvent event) {
        event.setRespawnLocation(match.arena.ready() && (match.playing() || match.team(event.getPlayer()) != null)
            ? match.arena.overlook() : match.lobby);
    }

    @EventHandler
    public void postRespawn(PlayerPostRespawnEvent event) { match.postRespawn(event.getPlayer()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (!(event.getEntity() instanceof Player victim)) {
            if (match.shopkeeper(event.getEntity()) != null) event.setCancelled(true);
            return;
        }
        Entity origin = event.getDamageSource().getCausingEntity();
        Entity direct = event.getDamageSource().getDirectEntity();
        Player source = attacker(origin);
        if (source == null) source = attacker(direct);
        var dragon = match.dragonOwner(origin);
        if (dragon == null) dragon = match.dragonOwner(direct);
        if (dragon != null) {
            if (!match.fighter(victim) || dragon.contains(victim)) event.setCancelled(true);
        } else if (!allowed(victim, source)) {
            event.setCancelled(true);
        } else if (event.getCause() == EntityDamageEvent.DamageCause.FALL) {
            event.setDamage(event.getDamage() * match.settings.mutator().fallMultiplier());
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void knockback(EntityPushedByEntityAttackEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !match.arena.contains(victim.getWorld())) return;
        var hit = event.getPushedBy();
        var dragon = match.dragonOwner(hit);
        if (dragon != null ? !match.fighter(victim) || dragon.contains(victim) : !allowed(victim, attacker(hit))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void trackKnockback(EntityPushedByEntityAttackEvent event) {
        if (!(event.getEntity() instanceof Player victim) || !match.fighter(victim) || event.getKnockback().isZero()) return;
        var source = attacker(event.getPushedBy());
        if (source != null && !source.equals(victim) && allowed(victim, source)) match.session.recordKnockback(source, victim);
    }

    private boolean allowed(Player victim, Player source) {
        if (!match.fighter(victim)) return false;
        var home = match.team(victim);
        if (source != null && !source.equals(victim)) {
            if (!match.fighter(source) || match.team(source) == home
                || match.arena.spawnArea(match.team(source).base, source.getLocation())) return false;
            match.life(source).protectedUntil = 0;
        }
        return !match.arena.spawnArea(home.base, victim.getLocation()) && match.life(victim).protectedUntil <= match.time();
    }

    private static Player attacker(Entity entity) {
        if (entity instanceof Player player) return player;
        if (entity instanceof Projectile projectile && projectile.getShooter() instanceof Player player) return player;
        if (entity instanceof TNTPrimed tnt && tnt.getSource() instanceof Player player) return player;
        return null;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void launch(ProjectileLaunchEvent event) {
        var projectile = event.getEntity();
        if (projectile.getShooter() instanceof Player source && match.fighter(source)) {
            match.api.cosmetics().projectile(source, projectile);
        }
    }

    @EventHandler
    public void egg(PlayerEggThrowEvent event) {
        if (match.arena.contains(event.getEgg().getWorld())) event.setHatching(false);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void move(PlayerMoveEvent event) {
        if (event.hasChangedBlock() && enterForbidden(event.getPlayer(), event.getTo())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void teleport(PlayerTeleportEvent event) {
        if (match.fighter(event.getPlayer()) && event.getCause() == PlayerTeleportEvent.TeleportCause.ENDER_PEARL
            && (!match.arena.contains(event.getTo().getWorld()) || enterForbidden(event.getPlayer(), event.getTo())
                || !match.settings.layout().buildHeight(event.getTo().getBlockY()))) event.setCancelled(true);
    }

    private boolean enterForbidden(Player player, Location where) {
        if (!match.fighter(player)) return false;
        for (var team : match.teams()) {
            if (team.roster.alive() && !team.contains(player) && match.arena.spawnArea(team.base, where)) return true;
        }
        return false;
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void breakBlock(BlockBreakEvent event) {
        var block = event.getBlock();
        var player = event.getPlayer();
        if (!match.fighter(player)) {
            event.setCancelled(true);
            return;
        }
        var target = match.bed(block);
        if (target != null && target.hasBed()) {
            event.setCancelled(true);
            if (!match.settings.mode().eggWars() && !target.contains(player))
                match.breakObjective(player, target, block.getLocation().add(0.5, 0.5, 0.5));
        } else if (!match.arena.placed(block)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void untrack(BlockBreakEvent event) { match.arena.forget(event.getBlock()); }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void place(BlockPlaceEvent event) {
        var player = event.getPlayer();
        var block = event.getBlock();
        if (!match.fighter(player) || !match.arena.canBuild(block)) {
            event.setCancelled(true);
            return;
        }
        Kind kind = match.gear.is(event.getItemInHand(), Kind.TNT) ? Kind.TNT
            : match.gear.is(event.getItemInHand(), Kind.TOWER) ? Kind.TOWER : Kind.NORMAL;
        if (kind == Kind.NORMAL) {
            if (!placeable(block.getType())) event.setCancelled(true);
            return;
        }
        event.setCancelled(true);
        var hand = event.getHand();
        var held = event.getItemInHand().clone();
        match.plugin.getServer().getScheduler().runTask(match.plugin, () -> {
            // The rejected vanilla placement has been rolled back before the utility changes blocks or inventory.
            if (!match.fighter(player) || !match.arena.canBuild(block) || !block.getType().isAir()
                || !held.isSimilar(player.getInventory().getItem(hand))) return;
            if (kind == Kind.TNT) match.utility.ignite(player, block, hand);
            else match.utility.tower(player, block, hand);
        });
    }

    private boolean placeable(Material type) {
        var forge = match.settings.mutator().forge();
        if (forge != null && type == forge.result()) return true;
        for (var offer : match.shops.catalog.category(ShopCatalog.Category.BLOCKS)) {
            for (var colour : ArenaPlan.Colour.values()) if (offer.material(colour) == type) return true;
        }
        return type == Material.SPONGE;
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void trackPlaced(BlockPlaceEvent event) { match.arena.track(event.getBlock()); }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void explosion(EntityExplodeEvent event) {
        if (!match.arena.contains(event.getLocation().getWorld())) return;
        if (!match.playing()) event.setCancelled(true);
        else filterExplosion(event.blockList());
        event.setYield(0);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void explosion(BlockExplodeEvent event) {
        if (!match.arena.contains(event.getBlock().getWorld())) return;
        if (!match.playing()) event.setCancelled(true);
        else filterExplosion(event.blockList());
        event.setYield(0);
    }

    private void filterExplosion(List<Block> blocks) {
        blocks.removeIf(block -> !match.arena.placed(block) || block.getType().name().endsWith("GLASS"));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void untrackExplosion(EntityExplodeEvent event) {
        if (match.arena.contains(event.getLocation().getWorld())) event.blockList().forEach(match.arena::forget);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void untrackExplosion(BlockExplodeEvent event) {
        if (match.arena.contains(event.getBlock().getWorld())) event.blockList().forEach(match.arena::forget);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void bucket(PlayerBucketEmptyEvent event) {
        if (!match.fighter(event.getPlayer()) || event.getBucket() != Material.WATER_BUCKET
            || !match.arena.canBuild(event.getBlock()) || !event.getBlock().getType().isAir()) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void flow(BlockFromToEvent event) {
        if (match.arena.contains(event.getBlock().getWorld())
            && (!match.playing() || !match.arena.canBuild(event.getToBlock()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void burn(BlockBurnEvent event) {
        if (match.arena.contains(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void ignite(BlockIgniteEvent event) {
        if (match.arena.contains(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void change(EntityChangeBlockEvent event) {
        if (match.arena.contains(event.getBlock().getWorld()) && !match.arena.placed(event.getBlock())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void npc(PlayerInteractEntityEvent event) {
        var shop = match.shopkeeper(event.getRightClicked());
        if (shop == null) return;
        event.setCancelled(true);
        if (event.getHand() == org.bukkit.inventory.EquipmentSlot.HAND && match.nearShop(event.getPlayer(), shop.team(), shop.upgrades())) {
            match.shops.open(event.getPlayer(), shop.upgrades());
        }
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void interact(PlayerInteractEvent event) {
        var player = event.getPlayer();
        if (!match.fighter(player)) {
            event.setCancelled(true);
            return;
        }
        var block = event.getClickedBlock();
        if (block != null && match.settings.mode().eggWars()) {
            var target = match.bed(block);
            if (target != null && target.hasBed()) {
                // Vanilla dragon eggs teleport on interaction, even before normal mining completes.
                event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
                if (event.getAction() == org.bukkit.event.block.Action.LEFT_CLICK_BLOCK
                    && event.getHand() == org.bukkit.inventory.EquipmentSlot.HAND)
                    match.hitEgg(player, target, block.getLocation());
                if (!event.getAction().isRightClick()) return;
            }
            if (event.getAction().isRightClick() && match.supplies.station(block)) {
                event.setCancelled(true);
                if (event.getHand() == org.bukkit.inventory.EquipmentSlot.HAND) match.supplies.upgrade(player, block);
                return;
            }
        }
        if (!event.getAction().isRightClick()) return;
        if (block != null && match.bed(block) != null && match.bed(block).hasBed()) {
            event.setUseInteractedBlock(org.bukkit.event.Event.Result.DENY);
        }
        if (event.getHand() != null && match.utility.use(player, event.getHand(), event.getItem())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void drink(PlayerItemConsumeEvent event) {
        var player = event.getPlayer();
        if (match.fighter(player) && match.gear.is(event.getItem(), Kind.MILK)) {
            match.life(player).milkUntil = match.time() + 20L * match.settings.utility().milk();
            match.tell(player, "milk", BedWarsMatch.number("seconds", match.settings.utility().milk()));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void vaultLoot(BlockDispenseLootEvent event) {
        if (!match.playing() || !match.arena.isVault(event.getBlock())) return;
        event.setDispensedLoot(match.settings.mutator().vaults().rewards().stream().map(BedWarsSettings.Reward::stack).toList());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void vaultPreview(VaultDisplayItemEvent event) {
        if (!match.playing() || !match.arena.isVault(event.getBlock())) return;
        var rewards = match.settings.mutator().vaults().rewards();
        event.setDisplayItem(rewards.get(Math.floorMod(match.time() / 20, rewards.size())).stack());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && !match.fighter(player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void collect(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player player && match.fighter(player)) {
            match.supplies.collect(event.getItem(), player.getUniqueId(), event.getItem().getItemStack().getAmount() - event.getRemaining());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void merge(ItemMergeEvent event) {
        if (match.supplies.tracked(event.getEntity()) != null || match.supplies.tracked(event.getTarget()) != null) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (!match.fighter(event.getPlayer()) || match.gear.bound(event.getItemDrop().getItemStack())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) {
        if (match.gear.bound(event.getOffHandItem())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !match.fighter(player)) return;
        if (event.getSlotType() == InventoryType.SlotType.ARMOR
            || (event.getClick() == org.bukkit.event.inventory.ClickType.SWAP_OFFHAND && match.gear.bound(event.getCurrentItem()))
            || (event.getClickedInventory() == player.getInventory() && event.getSlot() == 40 && match.gear.bound(event.getCursor()))
            || (event.getInventory().getType() == InventoryType.CRAFTER
                && (match.gear.bound(event.getCursor()) || match.gear.bound(event.getCurrentItem()) || event.getClick().isKeyboardClick()))) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void open(InventoryOpenEvent event) {
        if (!(event.getPlayer() instanceof Player player) || event.getInventory().getLocation() == null) return;
        var location = event.getInventory().getLocation();
        if (!match.fighter(player) || (event.getInventory().getType() == InventoryType.CRAFTER
            && !BedWarsArena.point(location.getBlock()).equals(match.team(player).base.crafter()))) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void drag(InventoryDragEvent event) {
        if (!(event.getWhoClicked() instanceof Player player) || !match.fighter(player)
            || !match.gear.bound(event.getOldCursor())) return;
        if (event.getInventory().getType() == InventoryType.CRAFTER
            && event.getRawSlots().stream().anyMatch(slot -> slot < event.getInventory().getSize())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void craft(CraftItemEvent event) {
        if (match.arena.contains(event.getWhoClicked().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void craft(CrafterCraftEvent event) {
        if (match.arena.contains(event.getBlock().getWorld())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void hunger(FoodLevelChangeEvent event) {
        if (event.getEntity() instanceof Player player && !match.fighter(player)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.NORMAL, ignoreCancelled = true)
    public void chat(AsyncChatEvent event) {
        var colour = match.chatColour(event.getPlayer().getUniqueId());
        if (colour == null) return;
        var previous = event.renderer();
        event.renderer((source, name, message, viewer) -> previous.render(source,
            match.text(viewer, "chat-name", component("team", match.colour(viewer, colour)), component("name", name)), message, viewer));
    }
}
