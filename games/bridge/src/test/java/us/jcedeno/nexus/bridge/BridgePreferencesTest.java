package us.jcedeno.nexus.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import java.time.LocalDate;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.persistence.PersistentDataType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class BridgePreferencesTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final PaperPreferences.Watch watch = mock(PaperPreferences.Watch.class);
    private BiConsumer<Player, ListPreferencesResponse> loaded;
    private Player player;
    private NamespacedKey legacyKey;
    private BridgeKit kit;

    @BeforeEach void setup() {
        paper.server().addSimpleWorld("bridge");
        paper.enable(plugin -> {
            legacyKey = new NamespacedKey(plugin, "hotbar");
            var config = MatchDriver.yaml(getClass(), "config.yml");
            var settings = BridgeSettings.load(config, Map.of(), 2, false, LocalDate.of(2026, 12, 2));
            kit = new BridgeKit(plugin, settings.kit());
            var preferences = mock(PaperPreferences.class);
            when(preferences.watch(eq(plugin), eq("bridge.hotbar"), any(), any())).thenAnswer(call -> {
                BiConsumer<Player, ListPreferencesResponse> callback = call.getArgument(2);
                loaded = (player, state) -> {
                    when(watch.snapshot(player)).thenReturn(Optional.of(state));
                    callback.accept(player, state);
                };
                return watch;
            });
            kit.bind(plugin, preferences);
        });
        player = paper.server().addPlayer("Bridge");
    }

    @Test void entitlementControlsWhichSlotsCanBeSelectedAndSaved() {
        var state = ListPreferencesResponse.newBuilder().setWritableSlots(4)
            .addDocuments(document("654321")).addDocuments(document("456789").toBuilder().setSlot(2)).build();
        loaded.accept(player, state);
        assertThat(kit.writableSlots(player)).isEqualTo(4);
        assertThat(kit.select(player, 2)).isTrue();
        assertThat(kit.layout(player)).isEqualTo("456789");
        when(watch.save(player, 2, ByteString.copyFromUtf8("987654")))
            .thenReturn(CompletableFuture.completedFuture(document("987654").toBuilder().setSlot(2).build()));
        assertThat(kit.save(player, "987654")).isCompleted();
        assertThat(kit.layout(player)).isEqualTo("987654");
        assertThat(kit.select(player, 0)).isTrue();
        assertThat(kit.layout(player)).isEqualTo("654321");
        assertThat(kit.select(player, 3)).isTrue();
        assertThat(kit.layout(player)).isEqualTo(BridgeKit.DEFAULT_LAYOUT);
        assertThat(kit.select(player, 4)).isFalse();

        loaded.accept(player, state.toBuilder().setWritableSlots(1).build());
        assertThat(kit.selected(player)).isZero();
        assertThat(kit.select(player, 2)).isFalse();
        assertThat(kit.layout(player)).isEqualTo("654321");
    }

    @Test void migratesLegacyLayoutOnlyWhenNoNetworkDocumentExists() {
        var data = player.getPersistentDataContainer();
        data.set(legacyKey, PersistentDataType.STRING, "654321");
        var receipt = new CompletableFuture<PreferenceDocument>();
        when(watch.save(player, 0, ByteString.copyFromUtf8("654321"))).thenReturn(receipt);

        loaded.accept(player, ListPreferencesResponse.newBuilder().setWritableSlots(1).build());
        assertThat(kit.layout(player)).isEqualTo("654321");
        assertThat(data.has(legacyKey)).isTrue();

        receipt.complete(document("654321"));
        assertThat(data.has(legacyKey)).isFalse();
        loaded.accept(player, state("654321"));
        verify(watch).save(player, 0, ByteString.copyFromUtf8("654321"));
    }

    @Test void authoritativeReloadDoesNotEraseTheLocalEditAfterAConflict() {
        var data = player.getPersistentDataContainer();
        data.set(legacyKey, PersistentDataType.STRING, "123456");
        assertThat(kit.layout(player)).isEqualTo(BridgeKit.DEFAULT_LAYOUT);
        loaded.accept(player, state("456789"));
        assertThat(kit.layout(player)).isEqualTo("456789");
        assertThat(data.has(legacyKey)).isFalse();

        var conflict = new NexusRpcException("aborted", "updated by another server");
        when(watch.save(player, 0, ByteString.copyFromUtf8("987654")))
            .thenReturn(CompletableFuture.failedFuture(conflict));
        assertThat(kit.save(player, "987654")).isCompletedExceptionally();
        loaded.accept(player, state("567891"));

        assertThat(kit.layout(player)).isEqualTo("987654");
    }

    private static ListPreferencesResponse state(String slots) {
        return ListPreferencesResponse.newBuilder().setWritableSlots(1).addDocuments(document(slots)).build();
    }

    private static PreferenceDocument document(String slots) {
        return PreferenceDocument.newBuilder().setSlot(0).setVersion(7).setData(ByteString.copyFromUtf8(slots)).build();
    }
}
