package us.jcedeno.nexus.uhc.team;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.entity.HumanEntity;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.game.team.Team;

/** Team-only shared inventories with optional scenario-controlled availability. */
public final class Backpacks implements AutoCloseable {
    private final Map<String, Inventory> storage = new HashMap<>();

    /** Opens or allocates the team's common backpack. */
    public Inventory inventory(Team team, Component title) {
        return storage.computeIfAbsent(team.id(), id -> Bukkit.createInventory(null, 27, title));
    }

    /** Releases a defeated team's backpack contents to the world once. */
    public void drop(Team team, Location where) {
        Inventory inventory = storage.remove(team.id());
        if (inventory != null) {
            List.copyOf(inventory.getViewers()).forEach(HumanEntity::closeInventory);
            for (ItemStack item : inventory.getContents()) {
                if (item != null && !item.isEmpty()) where.getWorld().dropItemNaturally(where, item);
            }
            inventory.clear();
        }
    }

    @Override
    public void close() {
        for (Inventory inventory : storage.values()) {
            List.copyOf(inventory.getViewers()).forEach(HumanEntity::closeInventory);
            inventory.clear();
        }
        storage.clear();
    }
}
