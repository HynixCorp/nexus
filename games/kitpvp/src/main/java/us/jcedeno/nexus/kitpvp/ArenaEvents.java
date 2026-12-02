package us.jcedeno.nexus.kitpvp;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

final class ArenaEvents {
    private final KitMatch match;
    private final NamespacedKey grant;
    private long lastAnnouncement = Long.MIN_VALUE;

    ArenaEvents(KitMatch match) {
        this.match = match;
        grant = match.key("event_window");
    }

    private long window(long seconds) { return Math.floorDiv(seconds, match.rules.rotationSeconds()); }

    private KitRules.ArenaEvent event(long window) {
        var rotation = match.rules.events();
        return rotation.get(Math.floorMod(window, rotation.size()));
    }

    Component name(Combat.Fighter fighter, long seconds) {
        if (!fighter.room.mixed() || match.rules.events().isEmpty()) return match.text(fighter.player, "sidebar.inactive");
        return match.text(fighter.player, "event." + event(window(seconds)).id());
    }

    void tick(Combat.Fighter fighter, long seconds, boolean pulse) {
        if (!fighter.room.mixed() || match.rules.events().isEmpty()) return;
        long window = window(seconds);
        var event = event(window);
        var player = fighter.player;
        if (lastAnnouncement != window) {
            lastAnnouncement = window;
            match.broadcast(fighter.room, "event-start", Placeholder.component("event", name(fighter, seconds)));
        }
        if (fighter.eventWindow != window) {
            if (fighter.eventWindow != Long.MIN_VALUE) expireItems(player, window);
            if (!match.inCombatArea(fighter)) return;
            fighter.eventWindow = window;
            event.items().forEach(item -> {
                var stack = match.roll(item);
                stack.editMeta(meta -> meta.getPersistentDataContainer().set(grant, PersistentDataType.LONG, window));
                player.getInventory().addItem(stack);
            });
        }
        if (pulse && match.inCombatArea(fighter)) {
            if (event.levitationTicks() > 0) {
                player.addPotionEffect(new PotionEffect(PotionEffectType.LEVITATION, event.levitationTicks(), 0, false, true));
            } else if (event.id().equals("breeze_storm")) {
                player.getWorld().spawnParticle(Particle.GUST, player.getLocation().add(0, 1, 0), 1);
            }
        }
    }

    private void expireItems(Player player, long window) {
        var inventory = player.getInventory();
        var contents = inventory.getContents();
        for (int slot = 0; slot < contents.length; slot++) {
            if (expired(contents[slot], window)) inventory.clear(slot);
        }
        if (expired(player.getItemOnCursor(), window)) player.setItemOnCursor(null);
    }

    private boolean expired(ItemStack item, long window) {
        return item != null && item.getPersistentDataContainer().getOrDefault(grant, PersistentDataType.LONG, window) != window;
    }
}
