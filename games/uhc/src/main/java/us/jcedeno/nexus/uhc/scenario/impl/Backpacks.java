package us.jcedeno.nexus.uhc.scenario.impl;

import org.bukkit.Material;

/** Open /backpack or /bp for shared team storage or a personal pack in solo. */
final class Backpacks extends Rule {
    Backpacks() {
        super("backpacks", "Backpacks", Material.CHEST, "Open /backpack or /bp for shared team storage or a personal pack in solo.");
    }

    @Override void stop() { context.closeScenarioBackpacks(); }
}
