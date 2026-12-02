package us.jcedeno.nexus.lobby;

import com.google.protobuf.ByteString;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;

/** Saves lobby visibility and course records through the network preference service. */
final class LobbyPreferences implements AutoCloseable {
    private final LobbyPlugin plugin;
    private final PaperPreferences service;
    private final NamespacedKey visibilityKey;
    private final Set<UUID> visibilityChangedWhileLoading = new HashSet<>();
    private final Set<UUID> attemptedRecordSync = new HashSet<>();
    private PaperPreferences.Watch visibility;
    private PaperPreferences.Watch parkour;
    private String course;

    LobbyPreferences(LobbyPlugin plugin) {
        this.plugin = plugin;
        visibilityKey = new NamespacedKey(plugin, "hide_players");
        service = plugin.getServer().getServicesManager().load(PaperPreferences.class);
        if (service != null) {
            visibility = service.watch(plugin, "lobby.visibility", this::visibilityLoaded, (player, error) -> {});
            watchCourse();
        }
    }

    void watchCourse() {
        if (service == null) return;
        String current = plugin.parkour.courseId();
        if (java.util.Objects.equals(course, current)) return;
        if (parkour != null) parkour.close();
        course = current;
        attemptedRecordSync.clear();
        parkour = course == null ? null : service.watch(plugin, "lobby.parkour." + course,
            this::recordLoaded, (player, error) -> {});
    }

    boolean hidden(Player player) {
        return player.getPersistentDataContainer().getOrDefault(visibilityKey, PersistentDataType.BYTE, (byte) 0) == 1;
    }

    void setHidden(Player player, boolean hide) {
        cacheVisibility(player, hide);
        if (visibility == null) return;
        if (visibility.snapshot(player).isPresent()) writeVisibility(player, hide);
        else visibilityChangedWhileLoading.add(player.getUniqueId());
    }

    private void visibilityLoaded(Player player, ListPreferencesResponse result) {
        if (visibilityChangedWhileLoading.remove(player.getUniqueId())) {
            writeVisibility(player, hidden(player));
            return;
        }
        String value = document(result);
        if (value.equals("1") || value.equals("0")) {
            boolean hide = value.equals("1");
            cacheVisibility(player, hide);
            plugin.world.applyVisibility(player, hide);
        } else if (value.isEmpty() && hidden(player)) {
            writeVisibility(player, true);
        }
    }

    private void writeVisibility(Player player, boolean hide) {
        plugin.receive(player, visibility.save(player, 0, ByteString.copyFromUtf8(hide ? "1" : "0")),
            ignored -> {}, error -> plugin.ui.say(player, "preferences.visibility-unsaved"));
    }

    private void cacheVisibility(Player player, boolean hide) {
        player.getPersistentDataContainer().set(visibilityKey, PersistentDataType.BYTE, (byte) (hide ? 1 : 0));
    }

    void saveRecord(Player player, long time) {
        if (parkour == null || parkour.snapshot(player).isEmpty()) return;
        plugin.receive(player, parkour.save(player, 0, ByteString.copyFromUtf8(Long.toString(time))),
            ignored -> {}, error -> plugin.ui.say(player, "preferences.record-unsaved"));
    }

    private void recordLoaded(Player player, ListPreferencesResponse result) {
        Long network = parseRecord(document(result));
        Long local = plugin.parkour.best(player);
        if (network != null && (local == null || network < local)) {
            plugin.parkour.cacheBest(player, network);
        } else if (local != null && (network == null || local < network) && attemptedRecordSync.add(player.getUniqueId())) {
            saveRecord(player, local);
        }
    }

    static Long parseRecord(String value) {
        if (!value.matches("[0-9]{1,19}")) return null;
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static String document(ListPreferencesResponse result) {
        return result.getDocumentsList().stream().filter(document -> document.getSlot() == 0)
            .findFirst().map(document -> document.getData().toStringUtf8()).orElse("");
    }

    void quit(Player player) {
        visibilityChangedWhileLoading.remove(player.getUniqueId());
        attemptedRecordSync.remove(player.getUniqueId());
    }

    @Override public void close() {
        if (visibility != null) visibility.close();
        if (parkour != null) parkour.close();
    }
}
