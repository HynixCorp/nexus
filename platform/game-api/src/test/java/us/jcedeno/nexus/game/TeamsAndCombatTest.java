package us.jcedeno.nexus.game;

import java.util.*;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.team.*;
import static org.assertj.core.api.Assertions.*;

class TeamsAndCombatTest {
    @Test void recentDistinctAttackersReceiveCreditOnlyOnce() {
        var hits = new HitHistory(10);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID(), victim = UUID.randomUUID();
        hits.record(victim, c, 0);
        hits.record(victim, a, 10);
        hits.record(victim, b, 11);
        hits.record(victim, a, 12);
        hits.record(victim, victim, 13);
        assertThat(hits.consume(victim, 21)).containsExactly(a, b);
        assertThat(hits.consume(victim, 21)).isEmpty();
    }

    @Test void autoFillPreservesFriendsAndBalancesFreeAgents() {
        var ids = IntStream.range(0, 10).mapToObj(i -> new UUID(0, i)).toList();
        var service = new DefaultTeamService("squads", () -> ids, id -> true);
        var friends = service.create(ids.getFirst());
        service.join(friends, ids.get(1));
        service.autoAssign();
        service.autoAssign();
        assertThat(service.teams()).extracting(t -> t.members().size()).containsExactlyInAnyOrder(4, 3, 3);
        assertThat(friends.members()).contains(ids.getFirst(), ids.get(1));
        assertThat(service.teams()).flatExtracting(Team::members).containsExactlyInAnyOrderElementsOf(ids);
    }

    @Test void groupsOfOneDoNotTurnADoublesMatchIntoSingles() {
        var ids = IntStream.range(0, 6).mapToObj(i -> new UUID(0, i)).toList();
        var service = new DefaultTeamService("doubles", () -> ids, id -> true);
        ids.forEach(service::create);
        service.autoAssign();
        assertThat(service.teams()).extracting(t -> t.members().size()).containsExactly(2, 2, 2);
    }

    @Test void cannotJoinFullOrDisbandedTeams() {
        var service = new DefaultTeamService("teams-1", List::of, id -> true);
        UUID a = UUID.randomUUID(), b = UUID.randomUUID();
        Team one = service.create(a), two = service.create(b);
        assertThat(service.join(one, b)).isFalse();
        assertThat(service.teamOf(b)).contains(two);
        service.leave(a);
        assertThat(service.join(one, b)).isFalse();
        assertThat(service.teams()).containsExactly(two);
    }
}
