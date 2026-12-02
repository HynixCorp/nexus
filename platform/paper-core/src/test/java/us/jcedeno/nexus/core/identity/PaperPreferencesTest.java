package us.jcedeno.nexus.core.identity;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.ByteString;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.bukkit.Bukkit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;
import us.jcedeno.nexus.proto.v1.PreferenceScope;
import us.jcedeno.nexus.testing.PaperExtension;

class PaperPreferencesTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final LinkedBlockingQueue<Read> reads = new LinkedBlockingQueue<>();
    private final LinkedBlockingQueue<Write> writes = new LinkedBlockingQueue<>();
    private final AtomicBoolean mainThreadIo = new AtomicBoolean();
    private PaperPreferences preferences;
    private PaperPreferences.Watch watch;

    @BeforeEach void start() {
        paper.enable(plugin -> {
            Schedulers.initialize(plugin);
            preferences = new PaperPreferences(plugin, new PaperPreferences.Backend() {
                @Override public CompletableFuture<ListPreferencesResponse> list(PreferenceScope scope) {
                    if (Bukkit.isPrimaryThread()) mainThreadIo.set(true);
                    var reply = new CompletableFuture<ListPreferencesResponse>();
                    reads.add(new Read(scope, reply));
                    return reply;
                }

                @Override public CompletableFuture<PreferenceDocument> put(PreferenceScope scope, int slot, ByteString data, long version) {
                    if (Bukkit.isPrimaryThread()) mainThreadIo.set(true);
                    var reply = new CompletableFuture<PreferenceDocument>();
                    writes.add(new Write(version, data, reply));
                    return reply;
                }
            }, () -> {}, 10);
            watch = preferences.watch(plugin, "bridge.hotbar", (player, result) -> {}, (player, error) -> {});
        });
    }

    @AfterEach void stop() {
        preferences.close();
    }

    @Test void loadsOnJoinAndCoalescesEditsWithTheLatestRevision() throws Exception {
        var player = paper.server().addPlayer("Bridge");
        until(() -> !reads.isEmpty());
        assertThat(watch.snapshot(player)).isEmpty();
        assertThat(watch.save(player, 0, bytes("unloaded")).isCompletedExceptionally()).isTrue();
        var load = reads.remove();
        assertThat(load.scope().getPlayerUuid()).isEqualTo(player.getUniqueId().toString());
        load.reply().complete(list(12, "original"));
        until(() -> watch.snapshot(player).isPresent());

        var superseded = watch.save(player, 0, bytes("first"));
        var latest = watch.save(player, 0, bytes("latest"));
        paper.server().getScheduler().performTicks(9);
        assertThat(writes).isEmpty();
        until(() -> !writes.isEmpty());
        var save = writes.remove();
        assertThat(save.data()).isEqualTo(bytes("latest"));
        assertThat(save.version()).isEqualTo(12);

        var finalEdit = watch.save(player, 0, bytes("second batch"));
        var flush = watch.flush(player);
        assertThat(writes).isEmpty();
        save.reply().complete(doc(22, "latest"));
        until(() -> !writes.isEmpty());
        assertThat(superseded.join()).isEqualTo(latest.join()).isEqualTo(doc(22, "latest"));
        var second = writes.remove();
        assertThat(second.version()).isEqualTo(22);
        second.reply().complete(doc(23, "second batch"));
        until(flush::isDone);
        assertThat(finalEdit.join()).isEqualTo(doc(23, "second batch"));
        assertThat(watch.snapshot(player).orElseThrow().getDocumentsList()).containsExactly(doc(23, "second batch"));
        assertThat(mainThreadIo).isFalse();
    }

    @Test void conflictReloadsAuthoritativeStateAndDropsQueuedEdits() throws Exception {
        var player = paper.server().addPlayer("Bridge");
        until(() -> !reads.isEmpty());
        reads.remove().reply().complete(list(12, "original"));
        until(() -> watch.snapshot(player).isPresent());

        var first = watch.save(player, 0, bytes("attempt"));
        watch.flush(player);
        until(() -> !writes.isEmpty());
        var failed = writes.remove();
        var queued = watch.save(player, 0, bytes("queued"));
        failed.reply().completeExceptionally(new NexusRpcException("aborted", "changed"));
        until(() -> !reads.isEmpty());
        assertThat(first.isCompletedExceptionally()).isTrue();
        assertThat(queued.isCompletedExceptionally()).isTrue();
        assertThat(watch.snapshot(player)).isEmpty();

        reads.remove().reply().complete(list(23, "other server"));
        until(() -> watch.snapshot(player).isPresent());
        assertThat(watch.snapshot(player).orElseThrow().getDocumentsList()).containsExactly(doc(23, "other server"));
        assertThat(writes).isEmpty();
    }

    private void until(BooleanSupplier ready) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
        while (!ready.getAsBoolean() && System.nanoTime() < deadline) {
            paper.server().getScheduler().performOneTick();
            Thread.sleep(2);
        }
        assertThat(ready.getAsBoolean()).isTrue();
    }

    private static ByteString bytes(String text) {
        return ByteString.copyFromUtf8(text);
    }

    private static PreferenceDocument doc(long version, String data) {
        return PreferenceDocument.newBuilder().setVersion(version).setData(bytes(data)).build();
    }

    private static ListPreferencesResponse list(long version, String data) {
        return ListPreferencesResponse.newBuilder().setWritableSlots(1).addDocuments(doc(version, data)).build();
    }

    private record Read(PreferenceScope scope, CompletableFuture<ListPreferencesResponse> reply) {}
    private record Write(long version, ByteString data, CompletableFuture<PreferenceDocument> reply) {}
}
