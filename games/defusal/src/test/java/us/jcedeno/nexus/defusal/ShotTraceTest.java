package us.jcedeno.nexus.defusal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.SplittableRandom;
import java.util.UUID;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;
import org.junit.jupiter.api.Test;

class ShotTraceTest {
    @Test void traceChoosesTheNearestBodyAndDistinguishesHeadshots() {
        var near = target(3);
        var far = target(6);
        var aim = new Vector(1, 0, 0);
        var targets = List.of(far, near);
        assertThat(ShotTrace.first(new Vector(0, 1.6, 0), aim, 20, targets))
            .isEqualTo(new ShotTrace.Hit(near.player(), true));
        assertThat(ShotTrace.first(new Vector(0, 1.1, 0), aim, 20, targets))
            .isEqualTo(new ShotTrace.Hit(near.player(), false));
        assertThat(ShotTrace.first(new Vector(0, 1.6, 0), aim, 2, targets)).isNull();
        assertThat(ShotTrace.first(new Vector(0, 1.6, 2), aim, 20, targets)).isNull();
    }

    @Test void spreadIsDeterministicAndRecoilRaisesTheShot() {
        var aim = new Vector(1, 0, 0);
        var first = ShotTrace.direction(aim, .02, 0, new SplittableRandom(123));
        var second = ShotTrace.direction(aim, .02, 0, new SplittableRandom(123));
        var recoil = ShotTrace.direction(aim, .02, .05, new SplittableRandom(123));
        assertThat(first).isEqualTo(second);
        assertThat(first.angle(aim)).isPositive().isLessThanOrEqualTo(.02f);
        assertThat(recoil.getY()).isGreaterThan(first.getY());
        assertThat(aim).isEqualTo(new Vector(1, 0, 0));
        assertThat(ShotTrace.direction(new Vector(0, 1, 0), .02, .05, new SplittableRandom(9)).length())
            .isCloseTo(1, org.assertj.core.data.Offset.offset(1e-8));
    }

    private static ShotTrace.Target target(double x) {
        return new ShotTrace.Target(UUID.randomUUID(), new BoundingBox(x, 0, -.3, x + .6, 1.8, .3), 1.45);
    }
}
