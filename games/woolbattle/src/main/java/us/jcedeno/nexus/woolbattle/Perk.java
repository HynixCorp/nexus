package us.jcedeno.nexus.woolbattle;

import java.util.Arrays;
import java.util.Optional;
import org.bukkit.Material;

enum Perk {
    DOUBLE_JUMP("double-jump", 6, null), GRAPPLE("grapple", 8, Material.FISHING_ROD),
    RESCUE("rescue", 12, Material.FEATHER), LAUNCHER("launcher", 5, null);

    final String id;
    final int defaultCooldown;
    final Material tool;

    Perk(String id, int defaultCooldown, Material tool) {
        this.id = id;
        this.defaultCooldown = defaultCooldown;
        this.tool = tool;
    }

    static Optional<Perk> find(String id) {
        return Arrays.stream(values()).filter(perk -> perk.id.equals(id)).findFirst();
    }

    String key() { return "woolbattle.perk." + id; }
}
