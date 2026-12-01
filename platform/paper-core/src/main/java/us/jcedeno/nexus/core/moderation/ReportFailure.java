package us.jcedeno.nexus.core.moderation;

import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import us.jcedeno.nexus.client.NexusRpcException;

/** Maps a failed {@code CreateReport} call to the message a reporter should see. */
enum ReportFailure {
    /** The reporter reached the per-player rate limit. */
    COOLDOWN("moderation.report.cooldown"),
    /** The same target was already reported for the same category on this server. */
    DUPLICATE("moderation.report.duplicate"),
    /** Any other failure, such as an unreachable or misconfigured service. */
    FAILED("moderation.report.failed");

    private final String messageKey;

    ReportFailure(String messageKey) {
        this.messageKey = messageKey;
    }

    /** Returns the language key for this failure. */
    String messageKey() {
        return messageKey;
    }

    /** Classifies a failure by the Connect code the moderation service assigns to each report limit. */
    static ReportFailure of(Throwable failure) {
        Throwable cause = failure;
        while ((cause instanceof CompletionException || cause instanceof ExecutionException) && cause.getCause() != null) {
            cause = cause.getCause();
        }
        if (!(cause instanceof NexusRpcException rpc)) return FAILED;
        return switch (rpc.code()) {
            case "resource_exhausted" -> COOLDOWN;
            case "already_exists" -> DUPLICATE;
            default -> FAILED;
        };
    }
}
