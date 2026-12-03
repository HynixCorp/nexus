package us.jcedeno.nexus.lifesteal;

import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockDispenseArmorEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.*;
import org.bukkit.inventory.CraftingInventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

/** Commits the ledger and post-exchange slots together before letting Paper change player data. */
final class InventoryEscrow implements Listener {
    private final LifestealPlugin game;
    private final NamespacedKey receiptKey;
    private final Set<UUID> writing = new HashSet<>();

    InventoryEscrow(LifestealPlugin game) {
        this.game = game;
        receiptKey = new NamespacedKey(game, "inventory-escrow");
    }

    boolean locked(Player player) {
        return writing.contains(player.getUniqueId());
    }

    boolean available(Player player) {
        return !locked(player) && !player.isDead() && !player.isHandRaised()
            && player.getOpenInventory().getTopInventory() instanceof CraftingInventory crafting
            && crafting.getType() == InventoryType.CRAFTING && player.getItemOnCursor().isEmpty()
            && Arrays.stream(crafting.getMatrix()).allMatch(item -> item == null || item.isEmpty());
    }

    boolean stage(Player player, ItemStack[] contents, BooleanSupplier changeLedger, Runnable afterCommit) {
        UUID id = player.getUniqueId();
        String encoded = Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(contents));
        var checkpoint = new Season.InventoryCheckpoint(UUID.randomUUID().toString(), encoded);
        if (!changeLedger.getAsBoolean()) return false;
        game.season.inventoryEscrow.put(id, checkpoint);
        writing.add(id);
        game.commitExchange(() -> {
            writing.remove(id);
            Player online = Bukkit.getPlayer(id);
            if (online != null) {
                recover(online);
                game.tell(online, "done");
            }
            afterCommit.run();
        });
        return true;
    }

    void recover(Player player) {
        if (locked(player)) return;
        var checkpoint = game.season.inventoryEscrow.get(player.getUniqueId());
        if (checkpoint == null) return;
        var pdc = player.getPersistentDataContainer();
        if (checkpoint.receipt().equals(pdc.get(receiptKey, PersistentDataType.STRING))) return;
        try {
            var contents = ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(checkpoint.contents()));
            var inventory = player.getInventory();
            int storageSize = inventory.getStorageContents().length;
            if (contents.length == storageSize + 1) {
                // Offhand heart transactions include one extra slot after the normal storage receipt.
                inventory.setStorageContents(Arrays.copyOf(contents, storageSize));
                inventory.setItemInOffHand(contents[storageSize]);
            } else {
                inventory.setStorageContents(contents);
            }
            pdc.set(receiptKey, PersistentDataType.STRING, checkpoint.receipt());
            // Save the receipt with the slots before the inventory can interact with the world.
            player.saveData();
        } catch (RuntimeException error) {
            game.failed(error);
            throw error;
        }
    }

    /** Plans a transfer without mutating live item stacks. Returns the absolute amount moved. */
    static int adjustDiamonds(ItemStack[] contents, int delta) {
        var diamond = ItemStack.of(Material.DIAMOND);
        int left = Math.abs(delta);
        for (int slot = 0; slot < contents.length && left > 0; slot++) {
            var item = contents[slot];
            if (item == null || !item.isSimilar(diamond)) continue;
            int amount = item.getAmount();
            int moved = Math.min(left, delta < 0 ? amount : Math.max(0, diamond.getMaxStackSize() - amount));
            int next = amount + (delta < 0 ? -moved : moved);
            contents[slot] = next == 0 ? null : diamond.asQuantity(next);
            left -= moved;
        }
        if (delta > 0) {
            for (int slot = 0; slot < contents.length && left > 0; slot++) {
                if (contents[slot] != null && !contents[slot].isEmpty()) continue;
                int moved = Math.min(left, diamond.getMaxStackSize());
                contents[slot] = diamond.asQuantity(moved);
                left -= moved;
            }
        }
        return Math.abs(delta) - left;
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void interact(PlayerInteractEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void interactEntity(PlayerInteractEntityEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void armorStand(PlayerArmorStandManipulateEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player p && locked(p)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void drag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player p && locked(p)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void open(InventoryOpenEvent event) {
        if (event.getPlayer() instanceof Player p && locked(p)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void drop(PlayerDropItemEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void pickup(EntityPickupItemEvent event) {
        if (event.getEntity() instanceof Player p && locked(p)) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void swap(PlayerSwapHandItemsEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void consume(PlayerItemConsumeEvent event) {
        if (locked(event.getPlayer())) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void equip(BlockDispenseArmorEvent event) {
        if (event.getTargetEntity() instanceof Player p && locked(p)) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void damage(EntityDamageEvent event) {
        if (event.getEntity() instanceof Player p && locked(p)
            || event.getDamageSource().getCausingEntity() instanceof Player attacker && locked(attacker))
            event.setCancelled(true);
    }
}
