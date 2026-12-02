package us.jcedeno.nexus.bridge;

import org.bukkit.Color;
import org.bukkit.Material;
import net.kyori.adventure.text.format.NamedTextColor;

enum Side {
    RED(-1, "red", Color.RED, NamedTextColor.RED, Material.RED_TERRACOTTA, Material.RED_CONCRETE),
    BLUE(1, "blue", Color.BLUE, NamedTextColor.BLUE, Material.BLUE_TERRACOTTA, Material.BLUE_CONCRETE);

    final int direction;
    final String id;
    final Color dye;
    final NamedTextColor textColor;
    final Material blocks;
    final Material floor;

    Side(int direction, String id, Color dye, NamedTextColor textColor, Material blocks, Material floor) {
        this.direction = direction;
        this.id = id;
        this.dye = dye;
        this.textColor = textColor;
        this.blocks = blocks;
        this.floor = floor;
    }

    Side opponent() {
        return this == RED ? BLUE : RED;
    }
}
