package us.jcedeno.nexus.ctw;

import com.google.protobuf.ByteString;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.game.GameSettings;

final class Kits {
    private final Rules rules;
    private final Map<String, Material> items = new HashMap<>();
    private final Map<UUID, String> choices = new HashMap<>();
    private final PaperPreferences.Watch watch;

    Kits(Plugin plugin, GameSettings settings, Rules rules) {
        this.rules = rules;
        Map.of("blade", "IRON_SWORD", "hammer", "MACE", "ranged", "CROSSBOW", "tool", "IRON_PICKAXE",
            "food-item", "COOKED_BEEF", "armour", "CHAINMAIL_CHESTPLATE").forEach((key, fallback) -> {
                Material material = Material.matchMaterial(settings.string("ctw.kit." + key, fallback));
                if (material == null || !material.isItem() || material.isAir())
                    throw new IllegalArgumentException("Invalid CTW kit material for " + key);
                items.put(key, material);
            });
        var preferences = plugin.getServer().getServicesManager().load(PaperPreferences.class);
        watch = preferences == null ? null : preferences.watch(plugin, "ctw.kit", (p, state) -> {
            String local = choices.get(p.getUniqueId());
            if (local != null) save(p, local);
        }, (p, e) -> plugin.getLogger().fine("CTW kit preference unavailable"));
    }

    void select(Player p, String kit) {
        choices.put(p.getUniqueId(), kit);
        if (watch != null && watch.snapshot(p).isPresent()) save(p, kit);
    }

    private void save(Player p, String kit) {
        watch.save(p, 0, ByteString.copyFromUtf8(kit));
    }

    private String selected(Player p) {
        String local = choices.get(p.getUniqueId());
        if (local != null || watch == null) return local == null ? "runner" : local;
        return watch.snapshot(p).stream().flatMap(state -> state.getDocumentsList().stream())
            .filter(doc -> doc.getSlot() == 0).findFirst().map(doc -> doc.getData().toStringUtf8()).orElse("runner");
    }

    void equip(Player p, Side side) {
        var inventory = p.getInventory();
        inventory.clear();
        boolean vault = selected(p).equals("vault");
        inventory.setItem(0, ItemStack.of(items.get(vault ? "hammer" : "blade")));
        inventory.setItem(1, ItemStack.of(items.get("tool")));
        inventory.setItem(2, ItemStack.of(side.blocks, rules.blocks()));
        inventory.setItem(3, ItemStack.of(items.get("food-item"), rules.food()));
        inventory.setItem(4, ItemStack.of(Material.WIND_CHARGE, rules.charges()));
        if (vault) {
            inventory.setItem(5, ItemStack.of(items.get("ranged")));
            inventory.setItem(6, ItemStack.of(Material.ARROW, rules.arrows()));
        }
        inventory.setChestplate(ItemStack.of(items.get("armour")));
        inventory.setHelmet(ItemStack.of(side.blocks));
        inventory.setHeldItemSlot(0);
    }

    void close() { if (watch != null) watch.close(); }
}
