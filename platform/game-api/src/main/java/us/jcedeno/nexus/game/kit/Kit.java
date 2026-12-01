package us.jcedeno.nexus.game.kit;

import java.util.*;
import java.util.random.RandomGenerator;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.potion.PotionEffect;
import us.jcedeno.nexus.game.loot.ItemRoll;

/** Named loadout. Applying overwrites configured slots and adds its potion effects. */
public record Kit(String id, Map<Integer, ItemRoll> items, Map<EquipmentSlot, ItemRoll> armor, List<PotionEffect> effects) {
    public Kit {
        items = Map.copyOf(items);
        armor = Map.copyOf(armor);
        effects = List.copyOf(effects);
        if (items.keySet().stream().anyMatch(i -> i < 0 || i >= 36)) throw new IllegalArgumentException("inventory slot outside 0..35");
    }
    public void apply(Player player, RandomGenerator random) {
        var inventory = player.getInventory();
        items.forEach((slot, item) -> inventory.setItem(slot, item.roll(random)));
        armor.forEach((slot, item) -> inventory.setItem(slot, item.roll(random)));
        player.addPotionEffects(effects);
    }
}
