package us.jcedeno.nexus.cosmetics;

import com.google.protobuf.ByteString;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;

/** Keeps visibility decisions immediately available to renderers, including async chat. */
final class Visibility {
    private final Plugin plugin;
    private final NamespacedKey legacyKey;
    private final Consumer<Player> hideDisplays;
    private final Consumer<Player> saveFailed;
    private final Set<UUID> hidden = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Boolean> edits = new HashMap<>();
    private final Set<UUID> initialReadFinished = new HashSet<>();
    private PaperPreferences.Watch watch;

    Visibility(Plugin plugin, Consumer<Player> hideDisplays, Consumer<Player> saveFailed) {
        this.plugin = plugin;
        this.legacyKey = new NamespacedKey(plugin, "hide-others");
        this.hideDisplays = hideDisplays;
        this.saveFailed = saveFailed;
    }

    void bind(PaperPreferences preferences) {
        if (preferences != null) {
            watch = preferences.watch(plugin, "cosmetics.visibility", this::loaded, (player, failure) -> {
                if (initialReadFinished.add(player.getUniqueId()) && edits.containsKey(player.getUniqueId()))
                    saveFailed.accept(player);
            });
        }
    }

    boolean hidden(UUID player) {
        return hidden.contains(player);
    }

    void join(Player player) {
        apply(player, edits.getOrDefault(player.getUniqueId(), legacyHidden(player)));
    }

    void quit(UUID id) {
        hidden.remove(id);
        initialReadFinished.remove(id);
        if (watch != null) edits.remove(id);
    }

    boolean toggle(Player player) {
        UUID id = player.getUniqueId();
        boolean hide = !hidden(id);
        edits.put(id, hide);
        apply(player, hide);
        if (watch != null && initialReadFinished.contains(id)) save(player, hide, true);
        return hide;
    }

    private boolean legacyHidden(Player player) {
        var data = player.getPersistentDataContainer();
        return data.has(legacyKey, PersistentDataType.BYTE) && data.get(legacyKey, PersistentDataType.BYTE) != 0;
    }

    private void apply(Player player, boolean hide) {
        if (hide) {
            if (hidden.add(player.getUniqueId())) hideDisplays.accept(player);
        } else {
            hidden.remove(player.getUniqueId());
        }
    }

    private void loaded(Player player, ListPreferencesResponse state) {
        UUID id = player.getUniqueId();
        boolean firstRead = initialReadFinished.add(id);
        if (edits.containsKey(id)) {
            if (firstRead) save(player, edits.get(id), true);
            return;
        }
        var saved = state.getDocumentsList().stream().filter(doc -> doc.getSlot() == 0).findFirst();
        if (saved.isEmpty()) {
            if (legacyHidden(player)) {
                edits.put(id, true);
                save(player, true, false);
            }
            return;
        }
        var bytes = saved.orElseThrow().getData();
        if (bytes.size() == 1 && (bytes.byteAt(0) == 0 || bytes.byteAt(0) == 1)) {
            apply(player, bytes.byteAt(0) == 1);
            player.getPersistentDataContainer().remove(legacyKey);
        }
    }

    private void save(Player player, boolean hide, boolean reportFailure) {
        var data = ByteString.copyFrom(new byte[]{(byte) (hide ? 1 : 0)});
        Schedulers.onMain(plugin, watch.save(player, 0, data), (saved, failure) -> {
            if (!player.isOnline()) return;
            if (failure == null) player.getPersistentDataContainer().remove(legacyKey);
            else if (reportFailure) saveFailed.accept(player);
        });
    }
}
