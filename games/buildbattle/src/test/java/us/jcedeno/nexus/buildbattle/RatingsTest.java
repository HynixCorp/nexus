package us.jcedeno.nexus.buildbattle;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.buildbattle.Ratings.Grade;
import us.jcedeno.nexus.buildbattle.Ratings.Score;

class RatingsTest {
    @Test void rejectsEachOwnerAndLocksEachVisitorAtTheirFirstRating() {
        UUID owner = UUID.randomUUID();
        UUID teammate = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        var plot = new Ratings(List.of(owner, teammate));
        assertThat(plot.vote(owner, Grade.SHOWPIECE)).isFalse();
        assertThat(plot.vote(teammate, Grade.SHOWPIECE)).isFalse();
        assertThat(plot.vote(first, Grade.ROUGH)).isTrue();
        assertThat(plot.vote(first, Grade.SHOWPIECE)).isFalse();
        assertThat(plot.vote(second, Grade.REMARKABLE)).isTrue();
        assertThat(plot.score(3)).isEqualTo(new Score(6, 2, 3));
    }

    @Test void ranksByExactAverageThenNumberOfVotesThenShuffledOrder() {
        var highest = new Score(6, 1, 3);
        var fractional = new Score(11, 2, 6);
        var popular = new Score(12, 3, 4);
        var earlier = new Score(8, 2, 0);
        var later = new Score(8, 2, 1);
        var empty = new Score(0, 0, 2);
        var scores = new ArrayList<>(List.of(later, highest, earlier, empty, popular, fractional));
        Collections.sort(scores);
        assertThat(scores).containsExactly(highest, fractional, popular, earlier, later, empty);
    }
}
