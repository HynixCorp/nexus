package us.jcedeno.nexus.skyblock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

final class PlotGridTest {
    @Test
    void slotsAreChunkAlignedAndSeparatedFromLobbyAndTrials() {
        var grid = new PlotGrid(192, 4, 80);
        var state = new RealmState(grid, "skyblock");
        var lobby = grid.center(0);
        for (int slot = 1; slot < grid.capacity(); slot++) {
            assertThat(state.allocate()).isEqualTo(slot);
            var center = grid.center(slot);
            assertThat(Math.floorMod(center.x(), 16)).isEqualTo(8);
            assertThat(Math.floorMod(center.z(), 16)).isEqualTo(8);
            assertThat(grid.slotAt(center.x() + 40, center.z() - 40)).isEqualTo(slot);
            var trial = grid.trial(slot);
            assertThat(Math.floorMod(trial.x(), 16)).isEqualTo(8);
            assertThat(Math.floorMod(trial.z(), 16)).isEqualTo(8);
            assertThat(grid.slotAt(trial.x() + RealmWorld.TRIAL_RADIUS, trial.z())).isEqualTo(slot);
            assertThat(trial.x() - RealmWorld.TRIAL_RADIUS - center.x()).isGreaterThan(grid.spacing() / 2 - 24);
            assertThat(grid.slotAt(center.x() + grid.spacing() / 2 - 2, center.z())).isEqualTo(slot);
            assertThat(grid.contains(slot, 40, lobby.x(), lobby.z())).isFalse();
        }
        assertThatThrownBy(state::allocate).isInstanceOf(IllegalStateException.class);
        assertThat(state.nextSlot).isEqualTo(grid.capacity());
        assertThat(grid.slotAt(-100, 8)).isEqualTo(-1);
    }
}
