package us.jcedeno.nexus.defusal;

import com.google.protobuf.ByteString;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.game.GameMessages;

final class SpectatorPreference {
    private static final ByteString MANUAL = ByteString.copyFromUtf8("manual");
    private static final ByteString AUTO = ByteString.copyFromUtf8("auto");
    private final Set<UUID> localManual = new HashSet<>();
    private final PaperPreferences.Watch watch;
    private final GameMessages messages;

    SpectatorPreference(Plugin plugin, GameMessages messages) {
        this.messages = messages;
        var preferences = plugin.getServer().getServicesManager().load(PaperPreferences.class);
        watch = preferences == null ? null : preferences.watch(plugin, "defusal.spectator",
            (player, state) -> {}, (player, failure) -> {});
    }

    boolean autoFollow(Player player) {
        if (watch == null) return !localManual.contains(player.getUniqueId());
        return watch.snapshot(player).map(state -> state.getDocumentsList().stream()
            .noneMatch(document -> document.getSlot() == 0 && document.getData().equals(MANUAL))).orElse(true);
    }

    void set(Player player, boolean enabled) {
        if (watch == null) {
            if (enabled) localManual.remove(player.getUniqueId());
            else localManual.add(player.getUniqueId());
            message(player, enabled, true);
        } else {
            watch.save(player, 0, enabled ? AUTO : MANUAL).whenComplete((receipt, error) ->
                message(player, enabled, error == null));
        }
    }

    private void message(Player player, boolean enabled, boolean saved) {
        if (!player.isOnline()) return;
        String key = saved ? enabled ? "autospectate-on" : "autospectate-off" : "autospectate-unavailable";
        player.sendMessage(messages.text(player, "defusal." + key));
    }
}
