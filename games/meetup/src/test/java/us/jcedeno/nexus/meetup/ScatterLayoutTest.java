package us.jcedeno.nexus.meetup;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

class ScatterLayoutTest {
    @Test
    void sixtyFourSoloPlayersFitInsideTheSmallestBorderWithoutWetOrDuplicateSpawns() {
        for (int round = 0; round < 50; round++) {
            long seed = new Random(round * 10L + 71).nextLong();
            var sides = ScatterLayout.place(Collections.nCopies(64, 1), 100, new Random(round),
                p -> MeetupTerrain.open(seed, p.x(), p.z()));
            assertThat(sides.stream().flatMap(List::stream).toList()).hasSize(64).doesNotHaveDuplicates()
                .allSatisfy(p -> {
                    assertThat(Math.max(Math.abs(p.x()), Math.abs(p.z()))).isLessThan(100);
                    assertThat(MeetupTerrain.open(seed, p.x(), p.z())).isTrue();
                });
        }
    }

    @Test
    void teammatesSpawnTogetherWhileSidesStayApart() {
        var sides = ScatterLayout.place(Collections.nCopies(16, 4), 100, new Random(42), p -> true);
        assertThat(sides).hasSize(16).allSatisfy(side -> {
            assertThat(side).hasSize(4);
            assertThat(side).allSatisfy(point -> assertThat(point.distanceTo(side.getFirst())).isLessThanOrEqualTo(4));
        });
        var anchors = sides.stream().map(List::getFirst).toList();
        for (int i = 0; i < anchors.size(); i++) {
            for (var other : anchors.subList(i + 1, anchors.size())) {
                assertThat(anchors.get(i).distanceTo(other)).isGreaterThanOrEqualTo(40);
            }
        }
    }
}
