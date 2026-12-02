package us.jcedeno.nexus.core.bedrock;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.IntConsumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.meta.ItemMeta;

/** Presents a button-based inventory menu using its existing labels and selection slots. */
public final class MenuForm {
    /** The proxy reported that it could not display the form. */
    public static final int UNAVAILABLE = -2;

    private MenuForm() {}

    /** Opens a native form and maps its result to the same inventory slot used by Java clients. */
    public static boolean show(Player player, Component title, Inventory inventory, Set<Integer> actions, IntConsumer answer) {
        var options = actions.stream().sorted().toList();
        if (options.isEmpty()) return false;
        var buttons = new ArrayList<Component>();
        var body = new ArrayList<Component>();
        var contents = inventory.getContents();
        for (int slot = 0; slot < contents.length; slot++) {
            var icon = contents[slot];
            if (icon == null || icon.isEmpty()) continue;
            ItemMeta meta = icon.getItemMeta();
            Component name = meta.hasItemName() ? meta.itemName() : meta.displayName();
            List<Component> lore = meta.lore();
            if (actions.contains(slot)) {
                var label = name == null ? Component.translatable(icon.getType().translationKey()) : name;
                if (lore != null) for (var line : lore) label = label.append(Component.newline()).append(line);
                buttons.add(label);
            } else if (name != null && !PlainTextComponentSerializer.plainText().serialize(name).isBlank()) {
                body.add(name);
                if (lore != null) body.addAll(lore);
            }
        }
        if (buttons.size() != options.size()) return false;
        return PlayerUi.showForm(player, title, body, buttons,
            selected -> answer.accept(selected < 0 ? selected : options.get(selected)));
    }
}
