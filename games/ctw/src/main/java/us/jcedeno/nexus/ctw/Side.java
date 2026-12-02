package us.jcedeno.nexus.ctw;

import org.bukkit.Material;

enum Side {
    WEST(-1, Material.RED_CONCRETE, Material.RED_WOOL, Material.ORANGE_WOOL),
    EAST(1, Material.BLUE_CONCRETE, Material.BLUE_WOOL, Material.CYAN_WOOL);

    final int sign;
    final Material blocks;
    private final Material[] colours;

    Side(int sign, Material blocks, Material... colours) {
        this.sign = sign;
        this.blocks = blocks;
        this.colours = colours;
    }

    Side enemy() { return this == WEST ? EAST : WEST; }
    Material wool(int index) { return colours[index]; }
}
