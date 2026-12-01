package us.jcedeno.nexus.uhc.world;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class ScatterBudgetTest {
    @Test void halvesNearTheMsptLimitAndKeepsOneTeleportAboveIt() {
        assertThat(ScatterBatch.budget(8, 20.0, 45)).isEqualTo(8);
        assertThat(ScatterBatch.budget(8, 35.9, 45)).isEqualTo(8);
        assertThat(ScatterBatch.budget(8, 36.0, 45)).isEqualTo(4);
        assertThat(ScatterBatch.budget(1, 40.0, 45)).isEqualTo(1);
        assertThat(ScatterBatch.budget(8, 45.0, 45)).isEqualTo(1);
        assertThat(ScatterBatch.budget(32, 120.0, 45)).isEqualTo(1);
    }
}
