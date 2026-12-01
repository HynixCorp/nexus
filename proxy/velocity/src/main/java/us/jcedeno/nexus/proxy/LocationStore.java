package us.jcedeno.nexus.proxy;

import com.google.protobuf.Timestamp;
import io.nats.client.Connection;
import io.nats.client.JetStreamApiException;
import io.nats.client.PublishOptions;
import io.nats.client.impl.Headers;
import java.io.IOException;
import us.jcedeno.nexus.client.NexusEvents;
import us.jcedeno.nexus.proto.v1.PlayerLocation;
import static io.nats.client.support.NatsJetStreamConstants.JS_NO_MESSAGE_FOUND_ERR;
import static io.nats.client.support.NatsJetStreamConstants.JS_WRONG_LAST_SEQUENCE;

/** Conditional KV writes. DEL records retain the owning token until the bucket TTL elapses. */
final class LocationStore {
    private static final String STREAM = "KV_" + NexusEvents.KV_PLAYERS;
    private static final String PREFIX = "$KV." + NexusEvents.KV_PLAYERS + ".";

    // KeyValue.get hides delete markers. Read the underlying record so a delayed first write
    // cannot recreate a location after a newer session has already logged out.
    static boolean write(Connection connection, PlayerLocation next, boolean delete) throws IOException, JetStreamApiException {
        String subject = PREFIX + next.getPlayer().getUuid();
        var management = connection.jetStreamManagement();
        var js = connection.jetStream();
        for (int attempt = 0; attempt < 8; attempt++) {
            long revision = 0;
            try {
                var entry = management.getLastMessage(STREAM, subject);
                revision = entry.getSeq();
                byte[] bytes = entry.getData();
                // Pre-upgrade deletes have empty bodies. Pre-upgrade locations have no token.
                var current = bytes == null ? PlayerLocation.getDefaultInstance() : PlayerLocation.parseFrom(bytes);
                int order = compareOwner(next, current);
                boolean deleted = entry.getHeaders() != null && "DEL".equals(entry.getHeaders().getFirst("KV-Operation"));
                if (order < 0 || (delete && order != 0) || (deleted && order == 0)) return false;
            } catch (JetStreamApiException missing) {
                if (missing.getApiErrorCode() != JS_NO_MESSAGE_FOUND_ERR) throw missing;
                if (delete) return false;
            }
            var options = PublishOptions.builder().expectedLastSubjectSequence(revision).build();
            var headers = new Headers();
            if (delete) headers.put("KV-Operation", "DEL");
            try {
                js.publish(subject, headers, next.toByteArray(), options);
                return true;
            } catch (JetStreamApiException conflict) {
                if (conflict.getApiErrorCode() != JS_WRONG_LAST_SEQUENCE || attempt == 7) throw conflict;
            }
        }
        throw new AssertionError();
    }

    private static int compareOwner(PlayerLocation left, PlayerLocation right) {
        Timestamp a = left.getSessionStartedAt(), b = right.getSessionStartedAt();
        int cmp = Long.compare(a.getSeconds(), b.getSeconds());
        if (cmp == 0) cmp = Integer.compare(a.getNanos(), b.getNanos());
        if (cmp == 0) cmp = left.getSessionId().compareTo(right.getSessionId());
        return cmp;
    }

    private LocationStore() {}
}
