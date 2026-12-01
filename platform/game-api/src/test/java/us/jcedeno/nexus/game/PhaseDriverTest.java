package us.jcedeno.nexus.game;

import java.util.*;
import org.bukkit.event.Listener;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.phase.Phase;
import us.jcedeno.nexus.proto.v1.GameState;
import static org.assertj.core.api.Assertions.*;

class PhaseDriverTest {
    @Test void transitionsInCallbacksAreSerializedAndTicksRestart() {
        var log = new ArrayList<String>();
        var driver = new PhaseDriver(l -> log.add("register"), l -> log.add("unregister"),
            (old, next) -> log.add("change " + next.id()));
        class Step implements Phase {
            final String id;
            Phase follow;
            Step(String id) { this.id = id; }
            public String id() { return id; }
            public GameState gameState() { return GameState.GAME_STATE_IN_GAME; }
            public List<Listener> listeners() { return List.of(new Listener() {}); }
            public void onEnter() {
                log.add("enter " + id);
                if (follow != null) driver.transition(follow);
            }
            public void onTick(long tick) { log.add(id + " " + tick); }
            public void onExit() { log.add("exit " + id); }
        }
        var lobby = new Step("lobby");
        driver.transition(lobby);
        driver.tick();
        var first = new Step("intro");
        first.follow = new Step("fight");
        driver.transition(first);
        driver.tick();
        assertThat(log).containsExactly("register", "change lobby", "enter lobby", "lobby 1", "exit lobby",
            "unregister", "register", "change intro", "enter intro", "exit intro", "unregister",
            "register", "change fight", "enter fight", "fight 1");
    }
}
