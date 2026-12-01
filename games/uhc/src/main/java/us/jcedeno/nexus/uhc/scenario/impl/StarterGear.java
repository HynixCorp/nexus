package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;

/** Issues equipment once to each online participant, including late joiners. */
abstract class StarterGear extends Rule {
    private final Set<UUID> issued = new HashSet<>();
    StarterGear(String id, String name, Material icon, String summary, String... conflicts) {
        super(id, name, icon, summary, conflicts);
    }
    @Override void start() {
        repeat(20, () -> online(player -> {
            if (issued.add(player.getUniqueId())) equip(player);
            replenish(player);
        }));
    }
    abstract void equip(Player player);
    void replenish(Player player) {}
    @Override void stop() { issued.clear(); }
}
