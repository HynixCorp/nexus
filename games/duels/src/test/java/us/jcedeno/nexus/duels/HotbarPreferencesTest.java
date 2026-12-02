package us.jcedeno.nexus.duels;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.testing.PaperExtension;

class HotbarPreferencesTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private static final String KIT = "axe_shield";
    private final PaperPreferences.Watch watch = mock(PaperPreferences.Watch.class);
    private BiConsumer<Player, ListPreferencesResponse> loaded;
    private HotbarLayouts layouts;

    @Test void loadsEntitledSlotsAndKeepsTheSelectedLocalLayoutOnAConflict() {
        paper.server().addSimpleWorld("duels");
        paper.enable(plugin -> {
            var preferences = mock(PaperPreferences.class);
            when(preferences.watch(eq(plugin), eq("duels.kit." + KIT), any(), any())).thenAnswer(call -> {
                loaded = call.getArgument(2);
                return watch;
            });
            layouts = new HotbarLayouts.Network(plugin, preferences, List.of(KIT));
        });

        var player = paper.server().addPlayer("Duelist");
        var id = player.getUniqueId();
        assertThat(layouts.writableSlots(player, KIT)).isZero();
        assertThat(layouts.order(id, KIT)).isEqualTo(HotbarLayouts.DEFAULT);

        var base = doc(0, new byte[]{1, 1, 2, 3, 4, 5, 6, 7, 8});
        var extra = doc(1, new byte[]{2, 1, 0, 3, 4, 5, 6, 7, 8});
        var state = ListPreferencesResponse.newBuilder().setWritableSlots(2).addDocuments(base).addDocuments(extra).build();
        when(watch.snapshot(player)).thenReturn(Optional.of(state));
        loaded.accept(player, state);

        assertThat(layouts.writableSlots(player, KIT)).isEqualTo(2);
        assertThat(layouts.order(id, KIT, 0)).isEqualTo(HotbarLayouts.DEFAULT);
        layouts.select(player, KIT, 1);
        assertThat(layouts.order(id, KIT)).startsWith(2, 1, 0);
        var edited = List.of(0, 2, 1, 3, 4, 5, 6, 7, 8);
        var encoded = ByteString.copyFrom(new byte[]{0, 2, 1, 3, 4, 5, 6, 7, 8});
        when(watch.save(player, 1, encoded)).thenReturn(
            CompletableFuture.failedFuture(new NexusRpcException("aborted", "changed")));
        assertThat(layouts.save(player, KIT, 1, edited)).isCompletedExceptionally();

        loaded.accept(player, state);
        assertThat(layouts.order(id, KIT)).isEqualTo(edited);
        var expired = state.toBuilder().setWritableSlots(1).build();
        when(watch.snapshot(player)).thenReturn(Optional.of(expired));
        loaded.accept(player, expired);
        assertThat(layouts.writableSlots(player, KIT)).isEqualTo(1);
        assertThat(layouts.selected(id, KIT)).isZero();
    }

    private static PreferenceDocument doc(int slot, byte[] order) {
        return PreferenceDocument.newBuilder().setSlot(slot).setVersion(4).setData(ByteString.copyFrom(order)).build();
    }
}
