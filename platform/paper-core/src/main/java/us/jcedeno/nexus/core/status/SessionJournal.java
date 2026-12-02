package us.jcedeno.nexus.core.status;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import us.jcedeno.nexus.proto.v1.SessionResult;

/** Serializes bounded journal checkpoints without doing disk I/O on the game thread. */
final class SessionJournal {
    private static final int FORMAT = 0x4e585301;
    private static final int MAX_WINDOWS = 4;
    private static final int MAX_WINDOW_BYTES = 1 << 20;
    private final Path file;
    private final Executor io;
    private CompletableFuture<?> tail = CompletableFuture.completedFuture(null);

    SessionJournal(Path file, Executor io) {
        this.file = file.toAbsolutePath();
        this.io = io;
    }

    CompletableFuture<List<SessionResult>> load() {
        var loaded = CompletableFuture.supplyAsync(() -> {
            try {
                return read();
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }, io);
        tail = loaded;
        return loaded;
    }

    CompletableFuture<Void> write(List<SessionResult> windows) {
        var saved = tail.handleAsync((ignored, previous) -> {
            try {
                replace(windows);
                return (Void) null;
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
        }, io);
        tail = saved;
        return saved;
    }

    private List<SessionResult> read() throws IOException {
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(file)))) {
            if (in.readInt() != FORMAT) throw new IOException("Unsupported session journal format");
            int count = in.readInt();
            if (count < 0 || count > MAX_WINDOWS) throw new IOException("Invalid session window count");
            var windows = new ArrayList<SessionResult>(count);
            for (int index = 0; index < count; index++) {
                int length = in.readInt();
                if (length <= 0 || length > MAX_WINDOW_BYTES) throw new IOException("Invalid session window size");
                var bytes = new byte[length];
                in.readFully(bytes);
                var window = SessionResult.parseFrom(bytes);
                var start = window.getWindowStart();
                if (!window.hasWindowStart() || start.getNanos() != 0 || start.getSeconds() % 60 != 0
                    || start.getSeconds() < Instant.MIN.getEpochSecond() || start.getSeconds() > Instant.MAX.getEpochSecond()) {
                    throw new IOException("Invalid session window timestamp");
                }
                for (String player : window.getStatsMap().keySet()) {
                    try {
                        UUID.fromString(player);
                    } catch (IllegalArgumentException invalid) {
                        throw new IOException("Invalid session journal player ID", invalid);
                    }
                }
                windows.add(window);
            }
            if (in.read() != -1) throw new IOException("Trailing data in session journal");
            return windows;
        } catch (NoSuchFileException absent) {
            return List.of();
        }
    }

    private void replace(List<SessionResult> windows) throws IOException {
        if (windows.size() > MAX_WINDOWS) throw new IOException("Too many session windows");
        Path directory = Files.createDirectories(file.getParent());
        // The agent's reserved staging prefix excludes interrupted journal writes from archives.
        Path staging = directory.resolve(".nexus-agent-write-session-results");
        try {
            try (var channel = FileChannel.open(staging, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING);
                 var out = new DataOutputStream(new BufferedOutputStream(Channels.newOutputStream(channel)))) {
                out.writeInt(FORMAT);
                out.writeInt(windows.size());
                for (var window : windows) {
                    out.writeInt(window.getSerializedSize());
                    window.writeTo(out);
                }
                out.flush();
                channel.force(true);
            }
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var parent = FileChannel.open(directory, StandardOpenOption.READ)) {
                parent.force(true);
            }
        } finally {
            Files.deleteIfExists(staging);
        }
    }
}
