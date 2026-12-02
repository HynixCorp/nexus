package us.jcedeno.nexus.pillars;

import com.google.protobuf.ByteString;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.game.GameMessages;

final class DropAlerts {
    private final PaperPreferences.Watch watch;
    private final NamespacedKey local;
    private final GameMessages text;

    DropAlerts(JavaPlugin plugin) {
        local = new NamespacedKey(plugin, "alerts");
        text = new GameMessages(plugin);
        var prefs = plugin.getServer().getServicesManager().load(PaperPreferences.class);
        watch = prefs == null ? null : prefs.watch(plugin, "pillars.drop-alerts", (p, state) -> {}, (p, ex) -> {});
    }

    boolean enabled(Player player) {
        if (watch == null) return player.getPersistentDataContainer().getOrDefault(local, PersistentDataType.BOOLEAN, true);
        return watch.snapshot(player).stream().flatMap(s -> s.getDocumentsList().stream())
            .filter(doc -> doc.getSlot() == 0).noneMatch(doc -> doc.getData().toStringUtf8().equals("off"));
    }

    int set(Player player, boolean enabled) {
        String value = enabled ? "on" : "off";
        if (watch == null) {
            player.getPersistentDataContainer().set(local, PersistentDataType.BOOLEAN, enabled);
            player.sendMessage(text.text(player, "pillars.alerts-" + value));
        } else if (watch.snapshot(player).isEmpty()) {
            player.sendMessage(text.text(player, "pillars.unavailable"));
            return 0;
        } else {
            watch.save(player, 0, ByteString.copyFromUtf8(value)).whenComplete((receipt, failure) -> {
                if (player.isOnline()) player.sendMessage(text.text(player,
                    failure == null ? "pillars.alerts-" + value : "pillars.save-failed"));
            });
        }
        return 1;
    }
}
