package us.jcedeno.nexus.bots;

import java.util.regex.Pattern;
import org.geysermc.mcprotocollib.protocol.data.game.scoreboard.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.scoreboard.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SidebarTest {
    @Test void onlyEmitsScoresOnTheDisplayedObjectiveRegardlessOfPacketOrder() {
        var history = new Journal();
        var board = new Sidebar(history);
        board.score(new ClientboundSetScorePacket("hidden", "below-name", 1));
        board.score(new ClientboundSetScorePacket("visible", "nexus", 1));
        board.display(new ClientboundSetDisplayObjectivePacket(ScoreboardPosition.SIDEBAR, "nexus"));
        assertThat(history.find(0, "sidebar", Pattern.compile("visible"))).isNotNull();
        assertThat(history.find(0, "sidebar", Pattern.compile("hidden"))).isNull();
    }
}
