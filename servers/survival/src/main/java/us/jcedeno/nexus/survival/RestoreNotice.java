package us.jcedeno.nexus.survival;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.OptionalLong;

/** Reads this pod's single boot restore measurement from the agent's documented loopback metrics endpoint. */
final class RestoreNotice {
    private RestoreNotice() {}

    static OptionalLong read() {
        Duration timeout = Duration.ofSeconds(2);
        try (var client = HttpClient.newBuilder().connectTimeout(timeout).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:9101/metrics")).timeout(timeout).build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200) return seconds(response.body());
        } catch (java.io.IOException ignored) {
            // Missing telemetry is normal when the metrics listener is disabled.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return OptionalLong.empty();
    }

    static OptionalLong seconds(String metrics) {
        String prefix = "nexus_agent_snapshot_duration_seconds_sum{operation=\"restore\"} ";
        for (String line : metrics.lines().toList()) {
            if (line.startsWith(prefix)) {
                try {
                    double value = Double.parseDouble(line.substring(prefix.length()));
                    if (Double.isFinite(value) && value >= 0) return OptionalLong.of(Math.round(value));
                } catch (NumberFormatException ignored) { return OptionalLong.empty(); }
            }
        }
        return OptionalLong.empty();
    }
}
