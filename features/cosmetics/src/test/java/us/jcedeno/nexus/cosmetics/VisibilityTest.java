package us.jcedeno.nexus.cosmetics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.identity.PaperPreferences;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.testing.PaperExtension;

class VisibilityTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final ArrayList<Player> hidden = new ArrayList<>();
    private final ArrayList<Player> failed = new ArrayList<>();
    private final PaperPreferences.Watch watch = mock(PaperPreferences.Watch.class);
    private Visibility visibility;
    private BiConsumer<Player, ListPreferencesResponse> loaded;

    private void bind() {
        paper.server().addSimpleWorld("wardrobe");
        paper.enable(plugin -> {
            Schedulers.initialize(plugin);
            visibility = new Visibility(plugin, hidden::add, failed::add);
            var preferences = mock(PaperPreferences.class);
            when(preferences.watch(eq(plugin), eq("cosmetics.visibility"), any(), any())).thenAnswer(call -> {
                loaded = call.getArgument(2);
                return watch;
            });
            visibility.bind(preferences);
        });
    }

    @Test void savesTheLatestToggleMadeBeforeJoinReadCompletes() {
        bind();
        var player = paper.server().addPlayer("EarlyViewer");
        visibility.join(player);
        visibility.toggle(player);
        visibility.toggle(player);
        org.mockito.Mockito.verify(watch, org.mockito.Mockito.never()).save(any(), eq(0), any());
        when(watch.save(player, 0, bytes(0))).thenReturn(CompletableFuture.completedFuture(
            PreferenceDocument.newBuilder().setData(bytes(0)).build()));
        loaded.accept(player, ListPreferencesResponse.newBuilder().setWritableSlots(1)
            .addDocuments(PreferenceDocument.newBuilder().setSlot(0).setData(bytes(1))).build());
        org.mockito.Mockito.verify(watch).save(player, 0, bytes(0));
        assertThat(visibility.hidden(player.getUniqueId())).isFalse();
        assertThat(failed).isEmpty();
    }

    @Test void loadsPrivacyAndRetainsChangesAfterAConflict() {
        bind();
        var player = paper.server().addPlayer("Viewer");
        var id = player.getUniqueId();
        visibility.join(player);
        assertThat(visibility.hidden(id)).isFalse();
        var network = PreferenceDocument.newBuilder().setSlot(0).setVersion(4).setData(bytes(1)).build();
        loaded.accept(player, ListPreferencesResponse.newBuilder().setWritableSlots(1).addDocuments(network).build());
        assertThat(visibility.hidden(id)).isTrue();
        assertThat(hidden).containsExactly(player);

        when(watch.save(player, 0, bytes(0))).thenReturn(
            CompletableFuture.failedFuture(new NexusRpcException("aborted", "changed")));
        assertThat(visibility.toggle(player)).isFalse();
        loaded.accept(player, ListPreferencesResponse.newBuilder().setWritableSlots(1).addDocuments(network).build());
        assertThat(visibility.hidden(id)).isFalse();
        assertThat(failed).containsExactly(player);

        when(watch.save(player, 0, bytes(1))).thenReturn(CompletableFuture.completedFuture(network));
        assertThat(visibility.toggle(player)).isTrue();
        assertThat(failed).containsExactly(player);
    }

    private static ByteString bytes(int value) {
        return ByteString.copyFrom(new byte[]{(byte) value});
    }
}
