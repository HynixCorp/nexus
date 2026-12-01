package us.jcedeno.nexus.uhc.combat;

import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import com.destroystokyo.paper.profile.PlayerProfile;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.potion.PotionEffect;

/** Independent inventory and status snapshot for disconnect recovery and host revives. */
public final class PlayerSnapshot {
    private final ItemStack[] inventory;
    private final ItemStack[] armor;
    private final ItemStack mainHand;
    private final ItemStack offHand;
    private final Location location;
    private final PlayerProfile profile;
    private final int experience;
    private final int food;
    private final float saturation;
    private final double health;
    private final double maxHealth;
    private final double absorption;
    private final Collection<PotionEffect> effects;

    /** Captures player state before vanilla clears inventories on death or quit. */
    public PlayerSnapshot(Player player) {
        var items = player.getInventory();
        inventory = cloneItems(items.getContents());
        armor = cloneItems(items.getArmorContents());
        mainHand = items.getItemInMainHand().clone();
        offHand = items.getItemInOffHand().clone();
        location = player.getLocation();
        profile = player.getPlayerProfile();
        experience = player.calculateTotalExperiencePoints();
        food = player.getFoodLevel();
        saturation = player.getSaturation();
        health = player.getHealth();
        maxHealth = maxHealth(player);
        absorption = player.getAbsorptionAmount();
        effects = java.util.List.copyOf(player.getActivePotionEffects());
    }

    /** Restores the saved inventory and experience, retaining the position chosen by scatter. */
    public void restoreInventory(Player player) {
        player.getInventory().setContents(cloneItems(inventory));
        player.setExperienceLevelAndProgress(experience);
    }

    /** Restores status on reconnect, using remaining combat-body health where available. */
    public void restore(Player player, double remainingHealth) {
        restoreInventory(player);
        player.clearActivePotionEffects();
        player.addPotionEffects(effects);
        player.setHealth(Math.clamp(remainingHealth, 1, maxHealth(player)));
        player.setAbsorptionAmount(absorption);
        player.setFoodLevel(food);
        player.setSaturation(saturation);
    }

    /** Copies visible equipment to a combat body. Its own equipment drops are suppressed. */
    public void equip(EntityEquipment equipment) {
        equipment.setArmorContents(cloneItems(armor));
        equipment.setItemInMainHand(mainHand.clone());
        equipment.setItemInOffHand(offHand.clone());
    }

    /** Returns copies of the saved armor, off-hand and storage items. */
    public List<ItemStack> drops() {
        return Arrays.stream(cloneItems(inventory)).filter(item -> item != null && !item.isEmpty()).toList();
    }

    /** The saved skin and identity for an offline victim's head. */
    public PlayerProfile profile() { return profile.clone(); }

    /** Original player position. */
    public Location location() { return location.clone(); }

    /** Original player health. */
    public double health() { return health; }

    /** Original maximum health, including scenario modifiers. */
    public double maxHealth() { return maxHealth; }

    /** Current maximum health, including modifiers. */
    public static double maxHealth(Player player) {
        var attribute = player.getAttribute(Attribute.MAX_HEALTH);
        return attribute == null ? 20 : attribute.getValue();
    }

    private static ItemStack[] cloneItems(ItemStack[] source) {
        return Arrays.stream(source).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }
}
