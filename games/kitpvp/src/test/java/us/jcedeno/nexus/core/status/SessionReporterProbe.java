package us.jcedeno.nexus.core.status;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.proto.v1.SessionResult;

/** Supplies the real session reporter with a controlled clock and an in-memory result endpoint. */
public final class SessionReporterProbe {
    private SessionReporterProbe() {}

    /** Starts the managed reporter and records each submitted payload. */
    public static SessionReporter start(Plugin plugin, Clock clock, List<SessionResult> out) {
        return new SessionReporter(plugin, result -> {
            out.add(result);
            return CompletableFuture.completedFuture(null);
        }, clock, true);
    }
}
