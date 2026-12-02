package us.jcedeno.nexus.buildbattle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.protobuf.ByteString;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;

class ThemeHistoryTest {
    @Test void mergesConflictWithTheLatestGroupHistoryThenUsesTheAcknowledgedVersion() throws Exception {
        var group = new FakeGroup();
        try (var history = new ThemeHistory(group, () -> {}, 3)) {
            assertThat(history.load().get(3, TimeUnit.SECONDS)).containsExactly("fox", "kite");
            var first = history.played("castle");
            var second = history.played("tree");
            assertThat(first.get(3, TimeUnit.SECONDS)).containsExactly("castle", "lighthouse", "fox");
            assertThat(second.get(3, TimeUnit.SECONDS)).containsExactly("tree", "castle", "lighthouse");
            assertThat(group.versions).containsExactly(4L, 8L, 9L);
            assertThat(group.saved.getData().toStringUtf8()).isEqualTo("tree\ncastle\nlighthouse");
        }
    }

    @Test void readsTheExistingStandaloneFileAndWritesTheBoundedHistory(@TempDir Path data) throws Exception {
        var plugin = mock(Plugin.class);
        when(plugin.getDataFolder()).thenReturn(data.toFile());
        var file = data.resolve("recent-themes.txt");
        Files.writeString(file, "Lighthouse\nFox\nKite\n");
        try (var history = ThemeHistory.open(plugin, true, 2)) {
            assertThat(history.load().get(3, TimeUnit.SECONDS)).containsExactly("lighthouse", "fox");
            assertThat(history.played("castle").get(3, TimeUnit.SECONDS)).containsExactly("castle", "lighthouse");
        }
        assertThat(Files.readAllLines(file)).containsExactly("castle", "lighthouse");
    }

    private static final class FakeGroup implements ThemeHistory.Backend {
        private final List<Long> versions = new ArrayList<>();
        private PreferenceDocument saved = document(4, ByteString.copyFromUtf8("Fox\nKite"));

        @Override public CompletableFuture<ListPreferencesResponse> list() {
            return CompletableFuture.completedFuture(ListPreferencesResponse.newBuilder()
                .setWritableSlots(1).addDocuments(saved).build());
        }

        @Override public CompletableFuture<PreferenceDocument> put(ByteString data, long version) {
            versions.add(version);
            if (version == 4) {
                saved = document(8, ByteString.copyFromUtf8("Lighthouse\nFox\nKite"));
                return CompletableFuture.failedFuture(new NexusRpcException("aborted", "updated by another server"));
            }
            assertThat(version).isEqualTo(saved.getVersion());
            saved = document(version + 1, data);
            return CompletableFuture.completedFuture(saved);
        }

        private static PreferenceDocument document(long version, ByteString data) {
            return PreferenceDocument.newBuilder().setSlot(0).setVersion(version).setData(data).build();
        }
    }
}
