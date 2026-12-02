package us.jcedeno.nexus.defusal;

import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.defusal.DefusalRound.Change.*;
import static us.jcedeno.nexus.defusal.DefusalRound.Site.A;
import static us.jcedeno.nexus.defusal.DefusalRound.Site.B;
import static us.jcedeno.nexus.defusal.DefusalTeam.EMBER;
import static us.jcedeno.nexus.defusal.DefusalTeam.TIDE;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;

class DefusalRoundTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private UUID attacker;
    private UUID teammate;
    private UUID defender;
    private DefusalRound round;

    @BeforeEach void setUp() {
        paper.server().addSimpleWorld("lobby");
        attacker = paper.server().addPlayer("Aster").getUniqueId();
        teammate = paper.server().addPlayer("Bee").getUniqueId();
        defender = paper.server().addPlayer("Cedar").getUniqueId();
        var roster = new LinkedHashMap<UUID, DefusalTeam>();
        roster.put(attacker, EMBER);
        roster.put(teammate, EMBER);
        roster.put(defender, TIDE);
        round = new DefusalRound(new DefusalRules.Timing(10, 40, 5, 20, 10, 4, 6), EMBER, roster, 0);
    }

    @Test void buyStartsLiveAndTheUnplantedClockAwardsDefenders() {
        assertThat(round.start(attacker, A, false, 9)).isFalse();
        assertThat(tick(9)).isEqualTo(NONE);
        assertThat(tick(10)).isEqualTo(LIVE);
        assertThat(tick(49)).isEqualTo(NONE);
        assertThat(tick(50)).isEqualTo(COMPLETE);
        assertThat(round.result()).isEqualTo(new DefusalRound.Result(TIDE, DefusalRound.Reason.TIME));
        assertThat(tick(51)).isEqualTo(NONE);
    }

    @Test void plantCanBeInterruptedAndTheKitShortensDefuse() {
        tick(10);
        assertThat(round.start(teammate, A, false, 10)).isFalse();
        assertThat(round.start(attacker, A, false, 10)).isTrue();
        assertThat(round.tick(12, channel -> false)).isEqualTo(INTERRUPTED);
        assertThat(round.start(attacker, B, false, 13)).isTrue();
        assertThat(tick(17)).isEqualTo(NONE);
        assertThat(tick(18)).isEqualTo(PLANTED);
        assertThat(round.site()).isEqualTo(B);
        assertThat(round.start(defender, A, true, 19)).isFalse();
        assertThat(round.start(defender, B, true, 19)).isTrue();
        assertThat(tick(22)).isEqualTo(NONE);
        assertThat(tick(23)).isEqualTo(DEFUSED);
        assertThat(round.result()).isEqualTo(new DefusalRound.Result(TIDE, DefusalRound.Reason.DEFUSE));
    }

    @Test void eliminationBeforePlantEndsRoundAndDroppedChargeIsRecoverable() {
        tick(10);
        round.start(attacker, A, false, 11);
        assertThat(round.remove(attacker)).isTrue();
        assertThat(round.channel()).isNull();
        assertThat(round.collect(defender)).isFalse();
        assertThat(round.collect(teammate)).isTrue();
        assertThat(round.start(teammate, B, false, 12)).isTrue();
        round.remove(teammate);
        assertThat(tick(13)).isEqualTo(COMPLETE);
        assertThat(round.result()).isEqualTo(new DefusalRound.Result(TIDE, DefusalRound.Reason.ELIMINATION));
    }

    @Test void plantedChargeSurvivesAttackerEliminationAndBeatsDefuseAtDeadline() {
        tick(10);
        round.start(attacker, A, false, 10);
        assertThat(tick(15)).isEqualTo(PLANTED);
        round.remove(attacker);
        round.remove(teammate);
        assertThat(round.start(defender, A, false, 25)).isTrue();
        assertThat(tick(34)).isEqualTo(NONE);
        assertThat(tick(35)).isEqualTo(COMPLETE);
        assertThat(round.result()).isEqualTo(new DefusalRound.Result(EMBER, DefusalRound.Reason.DETONATION));
    }

    @Test void halftimeChangesAttackersWithoutChangingTeamMembershipOrScore() {
        var config = us.jcedeno.nexus.testing.MatchDriver.yaml(DefusalRoundTest.class, "config.yml");
        var rules = DefusalRules.load(config, Map.of("defusal.halftime-rounds", "1", "defusal.wins-needed", "2"), 10, false);
        var score = new DefusalScore(rules, Map.of(attacker, EMBER, defender, TIDE));
        assertThat(score.finishRound(TIDE)).isFalse();
        assertThat(score.swapIfHalftime()).isTrue();
        assertThat(score.swapIfHalftime()).isFalse();
        assertThat(score.attackers()).isEqualTo(TIDE);
        assertThat(score.team(defender)).isEqualTo(TIDE);
        assertThat(score.wins(TIDE)).isEqualTo(1);
        assertThat(score.balance(defender)).isEqualTo(800);
        assertThat(score.finishRound(TIDE)).isTrue();
    }

    private DefusalRound.Change tick(long now) { return round.tick(now, channel -> true); }
}
