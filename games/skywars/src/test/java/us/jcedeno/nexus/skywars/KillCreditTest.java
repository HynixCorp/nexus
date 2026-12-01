package us.jcedeno.nexus.skywars;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.junit.jupiter.api.Test;

class KillCreditTest {
    private final UUID victim = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();

    @Test
    void creditsLastOpponentAndConsumesTheHitOnElimination() {
        var history = new KillCredit(200);
        history.hit(victim, first, 10);
        history.hit(victim, second, 30);
        history.hit(victim, victim, 31);
        assertThat(history.eliminate(victim, 230)).contains(second);
        assertThat(history.eliminate(victim, 230)).isEmpty();
    }

    @Test
    void expiredAndUnhitVictimsDoNotAwardCredit() {
        var history = new KillCredit(200);
        history.hit(victim, first, 10);
        assertThat(history.eliminate(victim, 211)).isEmpty();
        assertThat(history.eliminate(second, 211)).isEmpty();
    }
}
