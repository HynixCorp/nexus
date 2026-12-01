package us.jcedeno.nexus.core.moderation;

import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.ModerationChatLine;
import static org.assertj.core.api.Assertions.assertThat;

class ChatHistoryTest {
    @Test void retainsOnlyTheLastLinesVisibleToTheReporter() {
        UUID reporter = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        var history = new ChatHistory(2);
        history.join(reporter);
        history.join(other);
        history.record(line("old"), List.of(reporter, other));
        history.record(line("private"), List.of(other));
        history.record(line("recent"), List.of(reporter, other));
        var snapshot = history.snapshot(reporter);
        history.record(line("latest"), List.of(reporter));
        assertThat(snapshot).containsExactly(line("old"), line("recent"));
        assertThat(history.snapshot(reporter)).containsExactly(line("recent"), line("latest"));
        assertThat(history.snapshot(other)).containsExactly(line("private"), line("recent"));
        history.quit(reporter);
        history.join(reporter);
        assertThat(history.snapshot(reporter)).isEmpty();
    }

    private static ModerationChatLine line(String message) {
        return ModerationChatLine.newBuilder().setMessage(message).build();
    }
}
