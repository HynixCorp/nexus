package us.jcedeno.nexus.buildbattle;

import com.google.protobuf.ByteString;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.client.preferences.PreferencesClient;
import us.jcedeno.nexus.proto.v1.ListPreferencesResponse;
import us.jcedeno.nexus.proto.v1.PreferenceDocument;

/** Serializes recent-theme writes and reconciles competing writers in the same server group. */
final class ThemeHistory implements AutoCloseable {
    private static final int MAX_DOCUMENT_BYTES = 16 * 1024;
    private static final int CONFLICT_RETRIES = 3;

    interface Backend {
        CompletableFuture<ListPreferencesResponse> list();
        CompletableFuture<PreferenceDocument> put(ByteString data, long version);
    }

    private record State(List<String> themes, long version) {}

    private final Backend backend;
    private final Runnable close;
    private final int limit;
    private CompletableFuture<State> pending;

    static ThemeHistory open(Plugin plugin, boolean standalone, int limit) {
        var client = standalone || limit == 0 ? null : PreferencesClient.fromEnvironment(System.getenv());
        if (client == null) {
            var file = plugin.getDataFolder().toPath().resolve("recent-themes.txt");
            return new ThemeHistory(local(file), () -> {}, limit);
        }
        var scope = PreferencesClient.buildBattleHistory();
        return new ThemeHistory(new Backend() {
            @Override public CompletableFuture<ListPreferencesResponse> list() { return client.list(scope); }

            @Override public CompletableFuture<PreferenceDocument> put(ByteString data, long version) {
                return client.put(scope, 0, data, version);
            }
        }, client::close, limit);
    }

    ThemeHistory(Backend backend, Runnable close, int limit) {
        this.backend = backend;
        this.close = close;
        this.limit = limit;
        pending = limit == 0 ? CompletableFuture.completedFuture(new State(List.of(), 0)) : read();
    }

    CompletableFuture<List<String>> load() {
        return pending.thenApply(State::themes);
    }

    CompletableFuture<List<String>> played(String theme) {
        if (limit == 0) return load();
        pending = pending.handle((state, failure) -> state)
            .thenCompose(state -> state == null ? read() : CompletableFuture.completedFuture(state))
            .thenCompose(state -> merge(theme, state, CONFLICT_RETRIES));
        return load();
    }

    private CompletableFuture<State> read() {
        return CompletableFuture.supplyAsync(backend::list).thenCompose(reply -> reply)
            .thenApply(reply -> reply.getDocumentsList().stream().filter(doc -> doc.getSlot() == 0)
                .findFirst().map(this::decode).orElseGet(() -> new State(List.of(), 0)));
    }

    private CompletableFuture<State> merge(String theme, State state, int attemptsLeft) {
        var updated = normalize(Stream.concat(Stream.of(theme), state.themes().stream()));
        var data = ByteString.copyFromUtf8(String.join("\n", updated));
        while (data.size() > MAX_DOCUMENT_BYTES) {
            updated = updated.subList(0, updated.size() - 1);
            data = ByteString.copyFromUtf8(String.join("\n", updated));
        }
        var bytes = data;
        return CompletableFuture.supplyAsync(() -> backend.put(bytes, state.version())).thenCompose(reply -> reply)
            .thenApply(this::decode).exceptionallyCompose(failure -> {
                Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
                if (attemptsLeft > 0 && cause instanceof NexusRpcException rpc && rpc.code().equals("aborted")) {
                    return read().thenCompose(latest -> merge(theme, latest, attemptsLeft - 1));
                }
                return CompletableFuture.failedFuture(failure);
            });
    }

    private State decode(PreferenceDocument document) {
        var data = document.getData();
        var themes = data.size() <= MAX_DOCUMENT_BYTES && data.isValidUtf8()
            ? normalize(data.toStringUtf8().lines()) : List.<String>of();
        return new State(themes, document.getVersion());
    }

    private List<String> normalize(Stream<String> themes) {
        return themes.map(ThemeDeck::normalize).filter(theme -> !theme.isEmpty()).distinct().limit(limit).toList();
    }

    private static Backend local(Path file) {
        return new Backend() {
            @Override public CompletableFuture<ListPreferencesResponse> list() {
                var result = ListPreferencesResponse.newBuilder().setWritableSlots(1);
                try {
                    if (Files.isRegularFile(file) && Files.size(file) <= MAX_DOCUMENT_BYTES) {
                        result.addDocuments(document(ByteString.copyFrom(Files.readAllBytes(file)), 0));
                    }
                    return CompletableFuture.completedFuture(result.build());
                } catch (IOException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            }

            @Override public CompletableFuture<PreferenceDocument> put(ByteString data, long version) {
                var temporary = file.resolveSibling("recent-themes.tmp");
                try {
                    Files.writeString(temporary, data.toStringUtf8(), StandardCharsets.UTF_8);
                    Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                    return CompletableFuture.completedFuture(document(data, version + 1));
                } catch (IOException failure) {
                    return CompletableFuture.failedFuture(failure);
                }
            }
        };
    }

    private static PreferenceDocument document(ByteString data, long version) {
        return PreferenceDocument.newBuilder().setData(data).setVersion(version).build();
    }

    @Override public void close() {
        pending.whenComplete((ignored, failure) -> close.run());
    }
}
