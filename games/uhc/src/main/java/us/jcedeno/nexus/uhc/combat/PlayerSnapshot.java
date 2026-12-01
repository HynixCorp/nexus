package us.jcedeno.nexus.uhc.combat;

import java.util.Arrays;
import java.util.Collection;
import org.bukkit.Location;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.potion.PotionEffect;

/** Independent inventory and status snapshot for disconnect recovery and host revives. */
public final class PlayerSnapshot {
    private final ItemStack[] inventory;
    private final Location location;
    private final int experience;
    private final int food;
    private final float saturation;
    private final double health;
    private final double absorption;
    private final Collection<PotionEffect> effects;

    /** Captures player state before vanilla clears inventories on death or quit. */
    public PlayerSnapshot(Player player) {
        inventory = cloneItems(player.getInventory().getContents());
        location = player.getLocation();
        experience = player.calculateTotalExperiencePoints();
        food = player.getFoodLevel();
        saturation = player.getSaturation();
        health = player.getHealth();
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

    /** Drops one copy of the saved items at the specified position. */
    public void drop(Location where) {
        var world = where.getWorld();
        for (ItemStack item : cloneItems(inventory)) {
            if (item != null && !item.isEmpty()) {
                world.dropItemNaturally(where, item);
            }
        }
    }

    /** Original player position. */
    public Location location() { return location.clone(); }

    /** Original player health. */
    public double health() { return health; }

    /** Current maximum health, including modifiers. */
    public static double maxHealth(Player player) {
        var attribute = player.getAttribute(Attribute.MAX_HEALTH);
        return attribute == null ? 20 : attribute.getValue();
    }

    private static ItemStack[] cloneItems(ItemStack[] source) {
        return Arrays.stream(source).map(item -> item == null ? null : item.clone()).toArray(ItemStack[]::new);
    }
}
