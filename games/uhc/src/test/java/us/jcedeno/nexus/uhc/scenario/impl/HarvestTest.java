package us.jcedeno.nexus.uhc.scenario.impl;

import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

class HarvestTest {
    @Test void multipliersPreserveFortuneStacksAndRespectStackSizes() {
        Assertions.assertThat(Harvest.stacks(17, 3, 64)).containsExactly(51);
        Assertions.assertThat(Harvest.stacks(42, 3, 64)).containsExactly(64, 62);
        Assertions.assertThat(Harvest.stacks(16, 3, 16)).containsExactly(16, 16, 16);
        Assertions.assertThat(Harvest.stacks(0, 2, 64)).isEmpty();
        Assertions.assertThatIllegalArgumentException().isThrownBy(() -> Harvest.stacks(1, 2, 0));
    }

    @Test void capsHandlePartialAndExhaustedBudgets() {
        Assertions.assertThat(Harvest.allowed(14, 16, 7)).isEqualTo(2);
        Assertions.assertThat(Harvest.allowed(16, 16, 1)).isZero();
        Assertions.assertThat(Harvest.allowed(18, 16, 1)).isZero();
        Assertions.assertThat(Harvest.allowed(0, 16, 1)).isOne();
    }

    @Test void timersExpireAtTheDeadlineEvenIfAPollWasSkipped() {
        Assertions.assertThat(Harvest.remaining(40, 10)).isEqualTo(30);
        Assertions.assertThat(Harvest.remaining(40, 39)).isOne();
        Assertions.assertThat(Harvest.remaining(40, 40)).isZero();
        Assertions.assertThat(Harvest.remaining(40, 57)).isZero();
    }
}
