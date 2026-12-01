package us.jcedeno.nexus.bots;

import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class JournalTest {
    @Test void orderedAssertionsRequireANewPacketOnTheCorrectChannel() {
        var history = new Journal();
        history.add("chat", "Victory for NexusBot01!");
        history.add("title", "Victory for NexusBot01!");
        var pattern = Pattern.compile("NexusBot01");
        var chat = history.find(0, "chat", pattern);
        assertThat(history.find(chat.index(), "chat", pattern)).isNull();
        assertThat(history.find(chat.index(), "any", pattern).channel()).isEqualTo("title");
    }

    @Test void historyIsBoundedAndRetainsMonotonicIndices() {
        var history = new Journal();
        for (int i = 0; i < 2050; i++) history.add("chat", "packet " + i);
        assertThat(history.find(0, "chat", Pattern.compile("^packet 0$"))).isNull();
        assertThat(history.recent()).hasSize(16);
        assertThat(history.recent().getLast().index()).isEqualTo(2050);
    }
}
