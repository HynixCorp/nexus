package us.jcedeno.nexus.woolbattle;

import java.util.Locale;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Material;

enum Side {
    RED(Material.RED_WOOL, NamedTextColor.RED, 1, 0), BLUE(Material.BLUE_WOOL, NamedTextColor.BLUE, -1, 0),
    GREEN(Material.GREEN_WOOL, NamedTextColor.GREEN, 0, 1), YELLOW(Material.YELLOW_WOOL, NamedTextColor.YELLOW, 0, -1);

    final Material wool;
    final NamedTextColor color;
    final int x;
    final int z;

    Side(Material wool, NamedTextColor color, int x, int z) {
        this.wool = wool;
        this.color = color;
        this.x = x;
        this.z = z;
    }

    String key() { return "woolbattle.side." + name().toLowerCase(Locale.ROOT); }
}
