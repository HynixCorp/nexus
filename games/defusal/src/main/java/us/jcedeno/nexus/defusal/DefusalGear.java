package us.jcedeno.nexus.defusal;

import java.util.List;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import us.jcedeno.nexus.game.GameMessages;

final class DefusalGear {
    static final String CHARGE = "charge";
    static final List<String> PRODUCTS = List.of("reed", "sounder", "armor", "kit", "concussion", "smoke", "flash");
    static final int WEAPON_SLOT = 0;
    static final int CHARGE_SLOT = 7;
    private final NamespacedKey key;
    private final DefusalRules rules;
    private final GameMessages messages;

    DefusalGear(NamespacedKey key, DefusalRules rules, GameMessages messages) {
        this.key = key;
        this.rules = rules;
        this.messages = messages;
    }

    String id(ItemStack item) {
        return item == null || !item.hasItemMeta() ? null
            : item.getItemMeta().getPersistentDataContainer().get(key, PersistentDataType.STRING);
    }

    ItemStack item(Player player, String id, Material material) {
        var item = ItemStack.of(material);
        item.editMeta(meta -> {
            meta.displayName(messages.text(player, "defusal.item." + id));
            meta.setUnbreakable(true);
            meta.getPersistentDataContainer().set(key, PersistentDataType.STRING, id);
        });
        return item;
    }

    int price(String id) {
        return switch (id) {
            case "reed", "sounder" -> rules.weapons().get(id).price();
            case "armor" -> rules.utility().armor();
            case "kit" -> rules.utility().kit();
            case "concussion" -> rules.utility().concussion();
            case "smoke" -> rules.utility().smoke();
            case "flash" -> rules.utility().flash();
            default -> throw new IllegalArgumentException("Unknown Defusal product " + id);
        };
    }

    void give(Player player, DefusalLoadout loadout, String id) {
        loadout.add(id);
        switch (id) {
            case "reed", "sounder" -> equip(player, loadout, id);
            case "armor" -> player.getInventory().setChestplate(item(player, id, Material.IRON_CHESTPLATE));
            case "kit" -> player.getInventory().setItem(6, item(player, id, Material.SHEARS));
            case "concussion" -> player.getInventory().setItem(2, item(player, id, Material.WIND_CHARGE));
            case "smoke" -> player.getInventory().setItem(3, item(player, id, Material.GRAY_DYE));
            case "flash" -> player.getInventory().setItem(4, item(player, id, Material.GLOWSTONE_DUST));
            default -> throw new IllegalArgumentException("Unknown Defusal product " + id);
        }
    }

    void equip(Player player, DefusalLoadout loadout, String weapon) {
        var settings = rules.weapons().get(weapon);
        loadout.equip(weapon, settings);
        player.getInventory().setItem(WEAPON_SLOT, item(player, weapon, settings.model()));
    }

    void charge(Player player) {
        player.getInventory().setItem(CHARGE_SLOT, item(player, CHARGE, Material.RESPAWN_ANCHOR));
    }
}
