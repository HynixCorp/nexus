package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import us.jcedeno.nexus.uhc.scenario.UhcPlayerReadyEvent;

/** Issues equipment once to each online participant, including late joiners. */
abstract class StarterGear extends Rule {
    private final Set<UUID> issued = new HashSet<>();
    StarterGear(String id, String name, Material icon, String summary, String... conflicts) {
        super(id, name, icon, summary, conflicts);
    }
    @Override void start() {
        repeat(20, () -> online(this::apply));
    }

    @EventHandler public void ready(UhcPlayerReadyEvent event) {
        if (event.match() == context && playing(event.player())) apply(event.player());
    }

    private void apply(Player player) {
        if (issued.add(player.getUniqueId())) equip(player);
        replenish(player);
    }
    abstract void equip(Player player);
    void replenish(Player player) {}
    @Override void stop() { issued.clear(); }
}
