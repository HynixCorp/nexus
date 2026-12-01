package us.jcedeno.nexus.core.item;

import com.destroystokyo.paper.profile.ProfileProperty;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.meta.SkullMeta;

/** Builds Adventure-styled item stacks without sharing mutable item state with callers. */
public final class ItemBuilder {
    private final ItemStack item;
    private final ItemMeta meta;

    private ItemBuilder(ItemStack item) {
        this.item = item;
        meta = java.util.Objects.requireNonNull(item.getItemMeta(), "Item does not support metadata");
    }

    /** Starts with a single item of the supplied material. */
    public static ItemBuilder of(Material material) {
        return new ItemBuilder(ItemStack.of(material));
    }

    /** Starts from an independent copy of an existing stack. */
    public static ItemBuilder of(ItemStack item) {
        return new ItemBuilder(item.clone());
    }

    /** Sets the stack size. */
    public ItemBuilder amount(int amount) {
        item.setAmount(amount);
        return this;
    }

    /** Sets the visible name, removing the default italics unless specified explicitly. */
    public ItemBuilder name(Component name) {
        meta.customName(nonItalic(name));
        return this;
    }

    /** Sets the Adventure lore lines, preserving explicitly requested italics. */
    public ItemBuilder lore(List<Component> lines) {
        meta.lore(lines.stream().map(ItemBuilder::nonItalic).toList());
        return this;
    }

    /** Overrides the visual enchantment glint. */
    public ItemBuilder glow(boolean glow) {
        meta.setEnchantmentGlintOverride(glow);
        return this;
    }

    /** Adds flags for hiding selected tooltip details. */
    public ItemBuilder flags(ItemFlag... flags) {
        meta.addItemFlags(flags);
        return this;
    }

    /** Hides or shows the entire tooltip. */
    public ItemBuilder hideTooltip(boolean hide) {
        meta.setHideTooltip(hide);
        return this;
    }

    /** Sets a player head's base64 texture property without a profile lookup. */
    public ItemBuilder skullTexture(String base64) {
        if (!(meta instanceof SkullMeta skull)) throw new IllegalArgumentException("Skull textures require a player head");
        UUID id = UUID.nameUUIDFromBytes(base64.getBytes(StandardCharsets.UTF_8));
        var profile = Bukkit.getServer().createProfileExact(id, null);
        profile.setProperty(new ProfileProperty("textures", base64));
        skull.setPlayerProfile(profile);
        return this;
    }

    /** Returns an independent stack using the current settings. */
    public ItemStack build() {
        item.setItemMeta(meta);
        return item.clone();
    }

    private static Component nonItalic(Component component) {
        return component.decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}
