package us.jcedeno.nexus.cosmetics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;

class VisualBudgetTest {
    private final UUID one = UUID.randomUUID();
    private final UUID two = UUID.randomUUID();
    private final UUID three = UUID.randomUUID();
    private final VisualBudget budget;

    VisualBudgetTest() {
        var config = new YamlConfiguration();
        config.set("performance.particles-per-player-per-tick", 10);
        config.set("performance.particles-per-tick", 15);
        config.set("performance.displays-per-player", 2);
        config.set("performance.displays-total", 4);
        config.set("performance.display-spawns-per-tick", 2);
        budget = new VisualBudget(Settings.read(config, null));
    }

    @Test
    void budgetsParticlesBySourceAndViewerAndCountsEachDeliveryAgainstTheTick() {
        assertThat(budget.start(1, () -> 20)).isTrue();
        assertThat(budget.particles(one, two, 8)).isEqualTo(8);
        assertThat(budget.particles(one, three, 8)).isEqualTo(2);
        assertThat(budget.particles(three, two, 6)).isEqualTo(2);
        assertThat(budget.particles(two, three, 8)).isEqualTo(3);
        assertThat(budget.particles(two, one, 1)).isZero();
        budget.start(2, () -> 20);
        assertThat(budget.particles(one, two, 11)).isEqualTo(10);
    }

    @Test
    void appliesConcurrentAndTickBasedDisplayCapsAndPausesAtLowTps() {
        assertThat(budget.start(10, () -> 15)).isFalse();
        assertThat(budget.particles(one, two, 5)).isZero();
        assertThat(budget.display(one, 0, 0)).isFalse();
        assertThat(budget.start(11, () -> 19)).isTrue();
        assertThat(budget.display(one, 2, 3)).isFalse();
        assertThat(budget.display(one, 1, 4)).isFalse();
        assertThat(budget.display(one, 1, 3)).isTrue();
        assertThat(budget.display(one, 1, 3)).isFalse();
        assertThat(budget.display(two, 0, 1)).isTrue();
        assertThat(budget.display(three, 0, 1)).isFalse();
        assertThat(budget.start(11, () -> { throw new AssertionError("TPS resampled inside one tick"); })).isTrue();
        assertThat(budget.start(12, () -> 20)).isTrue();
        assertThat(budget.display(three, 0, 1)).isTrue();
    }
}
