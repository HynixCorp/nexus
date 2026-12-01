package us.jcedeno.nexus.uhc.combat;

import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.Collection;
import java.util.List;
import com.destroystokyo.paper.profile.PlayerProfile;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.attribute.Attribute;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.EntityEquipment;
import org.bukkit.potion.PotionEffect;
import us.jcedeno.nexus.uhc.world.MatchWorlds;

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

    private PlayerSnapshot(Saved saved, MatchWorlds worlds) {
        inventory = decodeItems(saved.inventory());
        var equipment = decodeItems(saved.equipment());
        armor = Arrays.copyOf(equipment, 4);
        mainHand = equipment[4];
        offHand = equipment[5];
        location = saved.position().in(worlds);
        profile = Bukkit.createProfile(saved.uuid(), saved.name());
        saved.properties().forEach(property -> profile.setProperty(
                new ProfileProperty(property.name(), property.value(), property.signature())));
        experience = saved.experience();
        food = saved.food();
        saturation = saved.saturation();
        health = saved.health();
        maxHealth = saved.maxHealth();
        absorption = saved.absorption();
        effects = saved.effects().stream().map(Effect::restore).toList();
    }

    /** Encodes Paper items and player status on the server thread. */
    public Saved save(Location position) {
        var equipment = Arrays.copyOf(armor, 6);
        equipment[4] = mainHand;
        equipment[5] = offHand;
        var properties = profile.getProperties().stream()
                .map(property -> new Property(property.getName(), property.getValue(), property.getSignature())).toList();
        return new Saved(encodeItems(inventory), encodeItems(equipment), MatchWorlds.Position.of(position), profile.getId(),
                profile.getName(), properties, experience, food, saturation, health, maxHealth, absorption,
                effects.stream().map(Effect::of).toList());
    }

    /** Restores a checkpoint inventory after its worlds have been loaded. */
    public static PlayerSnapshot from(Saved saved, MatchWorlds worlds) { return new PlayerSnapshot(saved, worlds); }

    /** Uses Paper's versioned item codec, including component data and empty slots. */
    public static String encodeItems(ItemStack[] items) {
        return Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(items));
    }

    /** Decodes an inventory saved with the Paper item codec. */
    public static ItemStack[] decodeItems(String encoded) {
        return ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(encoded));
    }

    /** Detached player state for checkpoint storage. */
    public record Saved(String inventory, String equipment, MatchWorlds.Position position, UUID uuid, String name,
                        List<Property> properties, int experience, int food, float saturation, double health,
                        double maxHealth, double absorption, List<Effect> effects) {}

    public record Property(String name, String value, String signature) {}

    public record Effect(String type, int duration, int amplifier, boolean ambient, boolean particles, boolean icon) {
        private static Effect of(PotionEffect effect) {
            return new Effect(Registry.MOB_EFFECT.getKeyOrThrow(effect.getType()).toString(), effect.getDuration(),
                    effect.getAmplifier(), effect.isAmbient(), effect.hasParticles(), effect.hasIcon());
        }

        private PotionEffect restore() {
            return new PotionEffect(Registry.MOB_EFFECT.getOrThrow(NamespacedKey.fromString(type)), duration,
                    amplifier, ambient, particles, icon);
        }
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
        equipment.setItemInMainHand(mainHand == null ? null : mainHand.clone());
        equipment.setItemInOffHand(offHand == null ? null : offHand.clone());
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
