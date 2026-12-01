package us.jcedeno.nexus.uhc.world;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.uhc.world.ScatterGeometry.Point;

class ScatterGeometryTest {
    @Test
    void handlesNegativeChunksAndMatchesEuclideanDistance() {
        assertThat(new Point(-1, -17).chunkX()).isEqualTo(-1);
        assertThat(new Point(-1, -17).chunkZ()).isEqualTo(-2);
        assertThat(ScatterGeometry.separated(new Point(-3, -4), List.of(new Point(0, 0)), 5)).isTrue();
        assertThat(ScatterGeometry.separated(new Point(-3, -4), List.of(new Point(0, 0)), 6)).isFalse();
    }

    @Test
    void samplesInsideAllBorderEdgesWithTheRequestedMargin() {
        Random random = new Random(8);
        for (int i = 0; i < 1000; i++) {
            Point point = ScatterGeometry.sample(random, 105, 6);
            assertThat(point.x()).isBetween(-46, 46);
            assertThat(point.z()).isBetween(-46, 46);
        }
    }
}
