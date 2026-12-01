package us.jcedeno.nexus.game.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class IslandLayoutTest {
    @Test
    void seedDeterminesLayoutAndPalettes() {
        IslandLayout first = IslandLayout.generate(42, 12, 7, 12, 4, 4, 7, 4);
        assertEquals(first, IslandLayout.generate(42, 12, 7, 12, 4, 4, 7, 4));
        assertThat(first).isNotEqualTo(IslandLayout.generate(43, 12, 7, 12, 4, 4, 7, 4));
        assertThat(first.islands().stream().map(IslandLayout.Island::palette).distinct().count()).isGreaterThan(1);
    }

    @ParameterizedTest
    @CsvSource({"12,0", "12,4", "8,4", "6,4", "6,12", "2,1"})
    void footprintsAreSeparatedAndBorderContainsThem(int spawns, int sides) {
        int gap = 7;
        for (long seed = 0; seed < 50; seed++) {
            var layout = IslandLayout.generate(seed, spawns, 7, 12, sides, 4, gap, 4);
            assertThat(layout.spawns()).hasSize(spawns);
            assertThat(layout.sides()).hasSize(sides);
            var islands = layout.islands();
            for (int i = 0; i < islands.size(); i++) {
                var a = islands.get(i);
                assertThat(Math.max(Math.abs(a.x()), Math.abs(a.z())) + a.radius())
                    .isLessThan(layout.borderSize() / 2);
                for (var b : islands.subList(i + 1, islands.size())) {
                    long separation = a.radius() + b.radius() + gap;
                    assertThat(a.distanceSquared(b)).isGreaterThanOrEqualTo(separation * separation);
                }
            }
        }
    }

    @Test
    void twoTeamsUseTheMostDistantCages() {
        var spawns = IslandLayout.generate(-7, 12, 7, 12, 0, 4, 7, 4).spawns();
        assertThat(spawns.getFirst().distanceSquared(spawns.get(1)))
            .isEqualTo(spawns.stream().mapToLong(spawns.getFirst()::distanceSquared).max().orElseThrow());
    }
}
