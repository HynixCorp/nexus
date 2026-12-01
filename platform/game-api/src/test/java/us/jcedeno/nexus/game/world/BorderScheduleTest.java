package us.jcedeno.nexus.game.world;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class BorderScheduleTest {
    @Test
    void holdsTheStartingRadiusThenShrinksLinearlyToTheFinalRadius() {
        var border = new BorderSchedule.Shrink(125, 5, 30, 120);
        assertThat(border.startsAt()).isEqualTo(600L);
        assertThat(border.endsAt()).isEqualTo(3000L);
        assertThat(border.radiusAt(0)).isEqualTo(125);
        assertThat(border.radiusAt(599)).isEqualTo(125);
        assertThat(border.radiusAt(600)).isEqualTo(125);
        assertThat(border.radiusAt(1800)).isEqualTo(65);
        assertThat(border.radiusAt(3000)).isEqualTo(5);
        assertThat(border.radiusAt(10000)).isEqualTo(5);
    }

    @Test
    void supportsImmediateShrinkAndRejectsInvalidSchedules() {
        assertThat(new BorderSchedule.Shrink(100, 10, 0, 10).radiusAt(100)).isEqualTo(55);
        assertThatThrownBy(() -> new BorderSchedule.Shrink(100, 100, 0, 10)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BorderSchedule.Shrink(100, 10, 0, 0)).isInstanceOf(IllegalArgumentException.class);
    }
}
