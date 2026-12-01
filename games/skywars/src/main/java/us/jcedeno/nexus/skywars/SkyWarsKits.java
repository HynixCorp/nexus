package us.jcedeno.nexus.skywars;

import java.util.ArrayList;
import java.util.List;
import java.util.random.RandomGenerator;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;
import us.jcedeno.nexus.game.loot.ItemRoll;

/** Configuration-backed kit selection. Permissions are the entitlement hook for a future store. */
final class SkyWarsKits {
    record Kit(String id, Material icon, String permission, List<ItemRoll> items) {
        boolean accessible(Player player) {
            return permission.isBlank() || player.hasPermission(permission);
        }

        void equip(Player player, RandomGenerator random) {
            for (ItemRoll item : items) {
                player.getInventory().addItem(item.rollOrdered(random));
            }
        }
    }

    private final List<Kit> kits;
    private final Kit defaultKit;

    SkyWarsKits(ConfigurationSection yaml) {
        var entries = yaml.getConfigurationSection("kits");
        if (entries == null || entries.getKeys(false).size() > 54) {
            throw new IllegalArgumentException("kits.yml must contain one to 54 kits");
        }
        var parsed = new ArrayList<Kit>();
        for (String id : entries.getKeys(false)) {
            var section = entries.getConfigurationSection(id);
            if (section == null || !id.matches("[a-z0-9-]+")) {
                throw new IllegalArgumentException("Invalid kit id " + id);
            }
            var items = section.getMapList("items").stream().map(ItemSpec::read).toList();
            if (items.size() > 36) {
                throw new IllegalArgumentException("Kit exceeds player inventory size: " + id);
            }
            parsed.add(new Kit(id, ItemSpec.material(section.getString("icon")),
                section.getString("permission", ""), items));
        }
        kits = List.copyOf(parsed);
        String fallback = yaml.getString("default-kit", "default");
        defaultKit = kits.stream().filter(kit -> kit.id().equals(fallback) && kit.permission().isBlank())
            .findFirst().orElseThrow(() -> new IllegalArgumentException("Default kit must exist and be unlocked"));
    }

    List<Kit> all() {
        return kits;
    }

    Kit selected(Kit requested, Player player) {
        return requested != null && requested.accessible(player) ? requested : defaultKit;
    }
}
