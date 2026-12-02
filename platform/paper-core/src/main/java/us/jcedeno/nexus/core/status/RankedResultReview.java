package us.jcedeno.nexus.core.status;

import java.time.Instant;
import java.util.Optional;
import us.jcedeno.nexus.proto.v1.MatchResult;

/** Optional Paper service queried once on the main thread before a ranked result is frozen for delivery. */
public interface RankedResultReview {
    /** Returns one participant UUID with high-confidence evidence from within this result's interval. */
    Optional<String> flaggedParticipant(MatchResult result, Instant finished);
}
