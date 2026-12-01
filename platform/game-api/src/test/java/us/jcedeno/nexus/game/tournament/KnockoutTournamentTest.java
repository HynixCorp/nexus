package us.jcedeno.nexus.game.tournament;

import java.util.HashSet;
import java.util.Random;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class KnockoutTournamentTest {
    private static KnockoutTournament field(int size, int seed) {
        return new KnockoutTournament(IntStream.range(0, size).mapToObj(i -> new UUID(0, i)).toList(), new Random(seed));
    }

    @Test void everyFieldProducesOneChampionAndExactlyNMinusOneVictories() {
        for (int size = 2; size <= 64; size++) {
            var tournament = field(size, size);
            int total = 0;
            while (tournament.survivors().size() > 1) {
                var draw = tournament.draw();
                var seen = new HashSet<UUID>();
                draw.bye().ifPresent(seen::add);
                for (var bout : draw.bouts()) {
                    assertThat(seen.add(bout.left())).isTrue();
                    assertThat(seen.add(bout.right())).isTrue();
                }
                assertThat(seen).isEqualTo(tournament.survivors());
                for (var bout : draw.bouts()) {
                    assertThat(tournament.lose(bout.right())).contains(bout.left());
                    assertThat(tournament.lose(bout.right())).isEmpty();
                    total++;
                }
            }
            assertThat(total).isEqualTo(size - 1);
        }
    }

    @Test void byeCannotRepeatWhileOtherSurvivorsHaveFewerByes() {
        var tournament = field(5, 2);
        var first = tournament.draw();
        first.bouts().forEach(b -> tournament.lose(b.right()));
        var second = tournament.draw();
        assertThat(second.bye()).isNotEqualTo(first.bye());
        var waiting = second.bye().orElseThrow();
        int before = tournament.victories(waiting);
        assertThat(tournament.lose(waiting)).isEmpty();
        assertThat(tournament.victories(waiting)).isEqualTo(before);
        second.bouts().forEach(b -> tournament.lose(b.left()));
        assertThat(tournament.survivors()).hasSize(1);
    }

    @Test void damageAndDecisionsAreIsolatedToTheCurrentDuel() {
        var tournament = field(4, 8);
        var bouts = tournament.draw().bouts();
        var first = bouts.getFirst();
        tournament.hit(first.right(), bouts.getLast().left(), 50);
        assertThat(tournament.timeoutWinner(first, 2, 2)).isEqualTo(first.left());
        tournament.hit(first.right(), first.left(), 3);
        assertThat(tournament.timeoutWinner(first, 2, 2)).isEqualTo(first.right());
        assertThat(tournament.timeoutWinner(first, 3, 2)).isEqualTo(first.left());
        assertThatThrownBy(tournament::draw).isInstanceOf(IllegalStateException.class);
        for (var bout : bouts) tournament.lose(bout.left());
        var last = tournament.draw().bouts().getFirst();
        assertThat(tournament.timeoutWinner(last, 1, 1)).isEqualTo(last.left());
    }

    @Test void winnerMayWithdrawWhileOtherPitsAreStillFighting() {
        var game = field(4, 7);
        var bouts = game.draw().bouts();
        var winner = game.lose(bouts.getFirst().left()).orElseThrow();
        assertThat(game.lose(winner)).isEmpty();
        assertThat(game.roundComplete()).isFalse();
        game.lose(bouts.getLast().right());
        assertThat(game.roundComplete()).isTrue();
        assertThat(game.survivors()).containsExactly(bouts.getLast().left());
    }
}
