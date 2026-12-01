package us.jcedeno.nexus.meetup;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class ScenarioBallotTest {
    private final Random random = new Random(217L);
    private final List<String> pool = List.of("Bowless", "NoClean", "Soup", "TimeBomb", "Fireless", "Rodless");

    @Test
    void drawsDistinctOptionsFromThePool() {
        var ballot = new ScenarioBallot<>(pool, 4, random);
        assertThat(ballot.options()).hasSize(4).doesNotHaveDuplicates().isSubsetOf(pool);
    }

    @Test
    void overwritesOneVoteAndRemovesDepartingVoters() {
        var ballot = new ScenarioBallot<>(pool, 4, random);
        UUID alex = new UUID(0, 1);
        UUID steve = new UUID(0, 2);
        String first = ballot.options().get(0);
        String second = ballot.options().get(1);

        ballot.vote(alex, first);
        ballot.vote(steve, first);
        assertThat(ballot.vote(alex, second)).isTrue();
        assertThat(ballot.vote(alex, "Absorptionless")).isFalse();
        assertThat(ballot.voteOf(alex)).isEqualTo(second);
        assertThat(ballot.count(first)).isEqualTo(1);
        ballot.remove(steve);

        assertThat(ballot.count(first)).isZero();
        assertThat(ballot.winner(random)).isEqualTo(second);
    }

    @Test
    void choosesOnlyLeadersWhenTiedAndAnyListedOptionWhenNobodyVotes() {
        var ballot = new ScenarioBallot<>(pool, 4, random);
        var winners = new HashSet<String>();

        for (int i = 0; i < 100; i++) winners.add(ballot.winner(random));
        assertThat(winners).containsExactlyInAnyOrderElementsOf(ballot.options());
        winners.clear();
        ballot.vote(new UUID(0, 1), ballot.options().get(0));
        ballot.vote(new UUID(0, 2), ballot.options().get(1));

        for (int i = 0; i < 100; i++) winners.add(ballot.winner(random));
        assertThat(winners).containsExactlyInAnyOrderElementsOf(ballot.options().subList(0, 2));
    }
}
