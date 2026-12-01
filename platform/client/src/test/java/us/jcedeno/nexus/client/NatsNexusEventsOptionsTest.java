package us.jcedeno.nexus.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.nats.client.Options;
import org.junit.jupiter.api.Test;

class NatsNexusEventsOptionsTest {
    @Test
    void perServerLoginUsesItsOwnReplyInbox() {
        // The broker grants a per-server login replies only under its own prefix.
        assertThat(NatsNexusEvents.perServerInboxPrefix("nats://nexus-server-srv-1a2b3c4d:s3cret@nexus-nats:4222"))
            .isEqualTo("_INBOX.nexus-server-srv-1a2b3c4d.");
        assertThat(NatsNexusEvents.perServerInboxPrefix("tls://nexus-server-lobby-x7:p%40ss@a:4222", "tls://nexus-server-lobby-x7:p%40ss@b:4222"))
            .isEqualTo("_INBOX.nexus-server-lobby-x7.");

        Options options = NatsNexusEvents.optionsForUrls(" nats://nexus-server-game-1:pw@nexus-nats:4222 ").build();
        assertThat(options.getInboxPrefix()).isEqualTo("_INBOX.nexus-server-game-1.");
    }

    @Test
    void roleAndAnonymousLoginsKeepTheDefaultInbox() {
        assertThat(NatsNexusEvents.perServerInboxPrefix("nats://lobby:pw@nexus-nats:4222")).isNull();
        assertThat(NatsNexusEvents.perServerInboxPrefix("nats://127.0.0.1:4222")).isNull();
        // A login that could widen the prefix with wildcards or extra tokens is not a per-server login.
        assertThat(NatsNexusEvents.perServerInboxPrefix("nats://nexus-server-a.%3E:pw@nexus-nats:4222")).isNull();
        assertThat(NatsNexusEvents.perServerInboxPrefix("nats://nexus-server-:pw@nexus-nats:4222")).isNull();
        assertThat(NatsNexusEvents.perServerInboxPrefix("not a url")).isNull();

        assertThat(NatsNexusEvents.optionsForUrls("nats://proxy:pw@a:4222,nats://proxy:pw@b:4222").build().getInboxPrefix())
            .isEqualTo(Options.DEFAULT_INBOX_PREFIX);
        assertThatThrownBy(() -> NatsNexusEvents.optionsForUrls(" , ")).isInstanceOf(IllegalArgumentException.class);
    }
}
