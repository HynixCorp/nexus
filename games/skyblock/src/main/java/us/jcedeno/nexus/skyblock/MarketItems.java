package us.jcedeno.nexus.skyblock;

import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

final class MarketItems {
    private final NamespacedKey revisionKey;
    private final Map<UUID, RealmState.Checkpoint> pending = new HashMap<>();

    MarketItems(NamespacedKey revisionKey) {
        this.revisionKey = revisionKey;
    }

    static String encode(ItemStack item) {
        return Base64.getEncoder().encodeToString(item.serializeAsBytes());
    }

    static ItemStack decode(String data) {
        return ItemStack.deserializeBytes(Base64.getDecoder().decode(data));
    }

    boolean locked(Player player) {
        return pending.containsKey(player.getUniqueId());
    }

    ItemStack[] extract(Player player, int count) {
        ItemStack[] contents = player.getInventory().getContents();
        int slot = player.getInventory().getHeldItemSlot();
        ItemStack item = contents[slot];
        if (item == null || item.getType().isAir() || count < 1 || count > item.getAmount()) return null;
        contents[slot] = count == item.getAmount() ? null : item.asQuantity(item.getAmount() - count);
        return contents;
    }

    ItemStack[] insert(Player player, ItemStack item) {
        ItemStack[] contents = player.getInventory().getContents();
        int left = item.getAmount();
        int storageSize = player.getInventory().getStorageContents().length;
        for (int slot = 0; slot < storageSize && left > 0; slot++) {
            ItemStack current = contents[slot];
            if (current == null || !current.isSimilar(item)) continue;
            int added = Math.min(left, Math.max(0, item.getMaxStackSize() - current.getAmount()));
            if (added == 0) continue;
            contents[slot] = current.asQuantity(current.getAmount() + added);
            left -= added;
        }
        for (int slot = 0; slot < storageSize && left > 0; slot++) {
            if (contents[slot] != null && contents[slot].getType() != Material.AIR) continue;
            int added = Math.min(left, item.getMaxStackSize());
            contents[slot] = item.asQuantity(added);
            left -= added;
        }
        return left == 0 ? contents : null;
    }

    // The saved revision and slots travel together in Paper's player data. Apply only after
    // the realm commits the corresponding escrow or mailbox mutation.
    RealmState.Checkpoint stage(RealmState state, Player player, ItemStack[] contents) {
        String encoded = Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(contents));
        UUID uuid = player.getUniqueId();
        var checkpoint = state.checkpoint(uuid, encoded);
        pending.put(uuid, checkpoint);
        return checkpoint;
    }

    void confirm(Player player, RealmState.Checkpoint checkpoint) {
        if (checkpoint == null) return;
        UUID uuid = player.getUniqueId();
        if (player.isOnline() && pending.get(uuid) == checkpoint) apply(player, checkpoint);
        pending.remove(uuid, checkpoint);
    }

    void release(UUID id, RealmState.Checkpoint checkpoint) {
        pending.remove(id, checkpoint);
    }

    void recover(Player player, RealmState.Checkpoint checkpoint) {
        if (checkpoint != null && !locked(player)) apply(player, checkpoint);
    }

    private void apply(Player player, RealmState.Checkpoint checkpoint) {
        var pdc = player.getPersistentDataContainer();
        long previous = pdc.getOrDefault(revisionKey, PersistentDataType.LONG, 0L);
        if (previous >= checkpoint.revision()) return;
        player.getInventory().setContents(ItemStack.deserializeItemsFromBytes(
            Base64.getDecoder().decode(checkpoint.inventory())));
        pdc.set(revisionKey, PersistentDataType.LONG, checkpoint.revision());
    }
}
