package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.Inventory;
import us.jcedeno.nexus.uhc.match.UhcMatch;

/** Open /backpack or /bp for shared team storage or a personal pack in solo. */
final class Backpacks extends Rule {
    Backpacks() {
        super("backpacks", "Backpacks", Material.CHEST, "Open /backpack or /bp for shared team storage or a personal pack in solo.");
    }

    // The match command owns access checks, storage and drops when the final teammate dies.
    @Override void stop() {
        if (!(context instanceof UhcMatch match)) return;
        boolean teamOption = match.rules().enabled(us.jcedeno.nexus.uhc.config.Rule.BACKPACKS)
                && match.session().teams().teamSize() > 1;
        if (teamOption) return;
        for (Player player : Bukkit.getOnlinePlayers()) {
            var view = player.getOpenInventory();
            Inventory top = view.getTopInventory();
            if (top.getType() != InventoryType.CHEST || top.getHolder() != null) continue;
            context.session().teams().teamOf(player.getUniqueId()).ifPresent(team -> {
                if (top.equals(match.backpacks().inventory(team, view.title()))) player.closeInventory();
            });
        }
    }
}
