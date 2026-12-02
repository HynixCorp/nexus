package us.jcedeno.nexus.tntgames;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TntRulesTest {
    private final UUID a = UUID.randomUUID();
    private final UUID b = UUID.randomUUID();

    @Test void vanishKeepsFirstContactAndDrainsOverdueTilesInOrder() {
        var queue = new BlockVanishQueue<String>();
        var removed = new ArrayList<String>();
        queue.schedule("lower", a, 14);
        queue.schedule("upper-west", a, 12);
        queue.schedule("upper-west", b, 18);
        queue.schedule("upper-east", b, 12);
        queue.expire(11, (tile, owner) -> removed.add(tile));
        assertThat(removed).isEmpty();
        queue.expire(20, (tile, owner) -> removed.add(tile + ":" + owner));
        assertThat(removed).containsExactly("upper-west:" + a, "upper-east:" + b, "lower:" + a);
        queue.schedule("upper-west", b, 22);
        queue.clear();
        queue.expire(100, (tile, owner) -> removed.add(tile));
        assertThat(removed).hasSize(3);
    }

    @Test void cooldownsAndChargesBelongToThePlayerAndAbility() {
        var jump = Powerups.Power.DOUBLE_JUMP;
        var wind = Powerups.Power.WIND_CHARGE;
        var powers = new Powerups(Map.of(jump, new Powerups.Rule(10, -1, 1, 1, 1),
            wind, new Powerups.Rule(3, 2, 1, 1, 1)));
        assertThat(powers.activate(a, jump, 1)).isTrue();
        assertThat(powers.activate(a, jump, 10)).isFalse();
        assertThat(powers.activate(b, jump, 10)).isTrue();
        assertThat(powers.activate(a, wind, 10)).isTrue();
        assertThat(powers.activate(a, jump, 11)).isTrue();
        assertThat(powers.activate(a, wind, 13)).isTrue();
        assertThat(powers.remaining(a, wind)).isZero();
        assertThat(powers.ready(a, wind, 500)).isFalse();
        assertThat(powers.remaining(b, wind)).isEqualTo(2);
    }

    @Test void positionJitterDoesNotExtendAntiCampingDeadline() {
        var camping = new Camping(20);
        camping.reset(a, 3, 7, 10);
        assertThat(camping.overdue(a, 3.3, 6.8, 29)).isFalse();
        assertThat(camping.overdue(a, 3.3, 6.8, 30)).isTrue();
        assertThat(camping.overdue(a, 4, 7, 30)).isFalse();
        assertThat(camping.overdue(a, 4, 7, 49)).isFalse();
        assertThat(camping.overdue(a, 4, 7, 50)).isTrue();
    }

    @Test void tagLocksImmediatePassBackAndSnapshotsAllExpiredHolders() {
        var tags = new TagRounds(new TntSettings.Tag(50, 10, 6, 2, .23, .29), 17);
        UUID c = UUID.randomUUID();
        UUID d = UUID.randomUUID();
        var roster = List.of(a, b, c, d);
        var holders = tags.start(roster, 10);
        UUID first = holders.getFirst();
        UUID other = holders.getLast();
        UUID safe = roster.stream().filter(id -> !holders.contains(id)).findFirst().orElseThrow();
        assertThat(tags.pass(first, other, 15)).isFalse();
        assertThat(tags.pass(first, safe, 15)).isTrue();
        assertThat(tags.pass(safe, first, 20)).isFalse();
        assertThat(tags.pass(safe, first, 21)).isTrue();
        assertThat(tags.pass(first, safe, 60)).isFalse();
        assertThat(tags.finishIfDue(59)).isNull();
        assertThat(tags.finishIfDue(60)).containsExactlyInAnyOrder(first, other);
        assertThat(tags.tagged(first)).isFalse();
        assertThat(tags.start(List.of(a, b), 70)).hasSize(1);
        assertThat(tags.number()).isEqualTo(2);
    }
}
