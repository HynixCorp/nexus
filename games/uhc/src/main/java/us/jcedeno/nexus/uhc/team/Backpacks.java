package us.jcedeno.nexus.uhc.team;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Optional;
import java.util.List;
import java.util.Map;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.entity.HumanEntity;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.uhc.combat.PlayerSnapshot;

/** Team-only shared inventories with optional scenario-controlled availability. */
public final class Backpacks implements AutoCloseable {
    private final Map<String, Inventory> storage = new HashMap<>();

    /** Opens or allocates the team's common backpack. */
    public Inventory inventory(Team team, Component title) {
        return storage.computeIfAbsent(team.id(), id -> Bukkit.createInventory(null, 27, title));
    }

    /** Finds a previously created backpack. */
    public Optional<Inventory> existing(Team team) { return Optional.ofNullable(storage.get(team.id())); }

    /** Encodes shared storage on the server thread. */
    public Map<String, String> snapshot() {
        var items = new HashMap<String, String>();
        storage.forEach((team, inventory) -> items.put(team, PlayerSnapshot.encodeItems(inventory.getContents())));
        return items;
    }

    /** Restores storage for the saved team IDs. */
    public void restore(Map<String, String> saved, Component title) {
        saved.forEach((team, encoded) -> {
            var inventory = Bukkit.createInventory(null, 27, title);
            inventory.setContents(PlayerSnapshot.decodeItems(encoded));
            storage.put(team, inventory);
        });
    }

    /** Closes all open views while retaining each team's items. */
    public void closeViews() { storage.values().forEach(Backpacks::closeViewers); }

    private static void closeViewers(Inventory inventory) {
        List.copyOf(inventory.getViewers()).forEach(HumanEntity::closeInventory);
    }

    /** Removes the final teammate's backpack and transfers its items to the death. */
    public List<ItemStack> drain(Team team) {
        Inventory inventory = storage.remove(team.id());
        if (inventory == null) return List.of();
        closeViewers(inventory);
        List<ItemStack> drops = new ArrayList<>();
        for (ItemStack item : inventory.getContents()) {
            if (item != null && !item.isEmpty()) drops.add(item.clone());
        }
        inventory.clear();
        return drops;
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
