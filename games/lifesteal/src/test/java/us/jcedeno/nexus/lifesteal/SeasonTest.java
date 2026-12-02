package us.jcedeno.nexus.lifesteal;

import java.util.*;
import org.junit.jupiter.api.*;
import static org.assertj.core.api.Assertions.*;

class SeasonTest {
    private final Season s = new Season();
    private final UUID a = UUID.randomUUID(), b = UUID.randomUUID(), c = UUID.randomUUID();
    @BeforeEach void start() {
        s.starts = 1000;
        s.ends = 10000;
        s.join(a, "Alice", 2, 1000);
        s.join(b, "Bea", 2, 1000);
        s.join(c, "Charles", 2, 1000);
    }
    @Test void transferBoundsAndPairExpiry() {
        assertThat(s.death(b, a, false, 1000, 500, 3, 0).gained()).isTrue();
        assertThat(s.members.get(a).hearts).isEqualTo(3);
        assertThat(s.members.get(b).hearts).isEqualTo(1);
        assertThat(s.death(a, b, false, 1499, 500, 3, 0).credited()).isFalse();
        assertThat(s.death(b, a, false, 1500, 500, 3, 0).eliminated()).isTrue();
        assertThat(s.gain(a, 3)).isFalse();
        assertThat(s.gain(b, 3)).isFalse();
        assertThat(s.members.get(a).stat("eliminations")).isOne();
    }
    @Test void duplicateDeathAndReviveOnlyProduceStatsOnce() {
        var events = new ArrayList<String>();
        s.reporter = (id,key,n) -> events.add(key + "=" + n);
        s.death(b, null, false, 1000, 500, 5, 9);
        s.death(b, a, false, 1100, 500, 5, 0);
        assertThat(s.revive(a, b, 1, 1200)).isTrue();
        assertThat(s.revive(c, b, 1, 1200)).isFalse();
        assertThat(s.members.get(b).hearts).isOne();
        assertThat(events).containsExactly("deaths=1", "hearts_lost=2", "hearts_gained=1", "revives=1");
    }
    @Test void deniedKillsCannotDrainEscrowOrEarnKills() {
        s.bounties.put(b, 79);
        assertThat(s.death(b, a, true, 1000, 500, 2, 0).credited()).isFalse();
        assertThat(s.bounties).containsEntry(b, 79);
        assertThat(s.death(b, c, false, 1100, 500, 2, 0).gained()).isFalse();
        assertThat(s.bounties).isEmpty();
        assertThat(s.members.get(c).purse).isEqualTo(79);
        assertThat(s.members.get(c).stat("eliminations")).isOne();
    }
    @Test void seasonClosesOnceWithStableResultsAfterWake() {
        assertThat(s.active(999)).isFalse();
        assertThat(s.active(1000)).isTrue();
        s.death(c, a, false, 2000, 100, 3, 0);
        assertThat(s.active(10000)).isFalse();
        assertThat(s.finish(10000)).isTrue();
        assertThat(s.podium).startsWith(a);
        assertThat(s.finish(10001)).isFalse();
        assertThat(s.death(b, a, false, 10001, 100, 9, 0).credited()).isFalse();
        assertThat(s.podium).hasSize(3);
    }
    @Test void inclusiveCuboidsRespectWorldAndTrust() {
        UUID world = UUID.randomUUID();
        var claim = new Season.Claim(a,world,-2,0,0,3,50,8,new HashSet<>(Set.of(b)));
        assertThat(claim.contains(world,3,50,8)).isTrue();
        assertThat(claim.contains(world,4,50,8)).isFalse();
        assertThat(claim.contains(UUID.randomUUID(),3,50,8)).isFalse();
        assertThat(claim.intersects(new Season.Claim(c,world,3,50,8,8,100,10,Set.of()))).isTrue();
        assertThat(claim.allows(a)).isTrue();
        assertThat(claim.allows(b)).isTrue();
        assertThat(claim.allows(c)).isFalse();
    }
}
