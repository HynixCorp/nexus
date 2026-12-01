package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.PlayerDeathEvent;
import us.jcedeno.nexus.uhc.scenario.UhcPlayerReadyEvent;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

/** Players have only their hotbar for storage. Excess items drop at their feet. */
final class NineSlots extends Rule {
    NineSlots() {
        super("nineslots", "NineSlots", Material.BARRIER, "Players have only their hotbar for storage. Excess items drop at their feet.");
    }

    private NamespacedKey key;
    private ItemStack blocker;

    @Override void start() {
        key = new NamespacedKey(context.plugin(), "nine_slots");
        blocker = new ItemStack(Material.BARRIER);
        blocker.editMeta(meta -> {
            meta.displayName(message("slot-name", "<gray>Locked slot"));
            meta.getPersistentDataContainer().set(key, PersistentDataType.BYTE, (byte) 1);
        });
        repeat(20, () -> online(this::lock));
    }

    private void lock(Player player) {
        var inventory = player.getInventory();
        List<ItemStack> displaced = new ArrayList<>();
        for (int slot = 9; slot < 36; slot++) {
            ItemStack current = inventory.getItem(slot);
            if (marked(current)) continue;
            if (current != null && !current.isEmpty()) displaced.add(current);
            inventory.setItem(slot, blocker.clone());
        }
        displaced.forEach(item -> give(player, item));
    }

    private boolean marked(ItemStack item) {
        return item != null && item.getType() == Material.BARRIER && item.getPersistentDataContainer().has(key);
    }

    private void unlock(Player player) {
        var inventory = player.getInventory();
        for (int i = 0; i < inventory.getSize(); i++) {
            if (marked(inventory.getItem(i))) inventory.clear(i);
        }
        if (marked(player.getItemOnCursor())) player.setItemOnCursor(null);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void ready(UhcPlayerReadyEvent event) {
        if (event.match() == context && playing(event.player())) lock(event.player());
    }

    @EventHandler(ignoreCancelled = true)
    public void click(InventoryClickEvent event) {
        if (event.getWhoClicked() instanceof Player player && playing(player)
                && (marked(event.getCurrentItem()) || marked(event.getCursor()))) event.setCancelled(true);
    }

    @EventHandler(ignoreCancelled = true)
    public void drag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && playing(player) && marked(event.getOldCursor())) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void death(PlayerDeathEvent event) {
        if (!playing(event.getEntity())) return;
        event.getDrops().removeIf(this::marked);
        event.getItemsToKeep().removeIf(this::marked);
        unlock(event.getEntity());
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void loot(UhcDeathLootEvent event) {
        if (deathInMatch(event)) event.drops().removeIf(this::marked);
    }

    @EventHandler
    public void movedWorld(PlayerChangedWorldEvent event) {
        if (inMatch(event.getFrom()) && !context.matchWorld(event.getPlayer().getWorld())) unlock(event.getPlayer());
    }

    @EventHandler public void quit(PlayerQuitEvent event) {
        if (inMatch(event.getPlayer().getWorld())) unlock(event.getPlayer());
    }
    @Override void stop() { Bukkit.getOnlinePlayers().forEach(this::unlock); }

}
