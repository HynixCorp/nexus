package us.jcedeno.nexus.guard;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Optional;
import us.jcedeno.nexus.core.status.RankedResultReview;
import us.jcedeno.nexus.proto.v1.MatchResult;

/** Retains detections across disconnects but limits them to the verified roster and match interval. */
final class MatchFlags implements RankedResultReview {
    private final LinkedHashMap<String, Instant> last = new LinkedHashMap<>();
    private final int capacity;

    MatchFlags(int capacity) { this.capacity = capacity; }

    void mark(String player, Instant when) {
        last.putLast(player, when);
        while (last.size() > capacity || last.firstEntry().getValue().isBefore(when.minus(Duration.ofHours(6)))) {
            last.pollFirstEntry();
        }
    }

    @Override public Optional<String> flaggedParticipant(MatchResult result, Instant finished) {
        if (!result.getMode().contains("ranked")) return Optional.empty();
        var start = finished.minusSeconds(Math.clamp(result.getDurationSeconds(), 0L, 21600L));
        for (var player : result.getParticipantsList()) {
            var time = last.get(player.getUuid());
            if (time != null && !time.isBefore(start) && !time.isAfter(finished)) return Optional.of(player.getUuid());
        }
        return Optional.empty();
    }
}
