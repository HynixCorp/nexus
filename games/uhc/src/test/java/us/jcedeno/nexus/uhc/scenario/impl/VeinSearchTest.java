package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.HashSet;
import java.util.Set;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;

class VeinSearchTest {
    private final VeinSearch.Cell root = new VeinSearch.Cell(16, -63, 32);

    @Test void evenAnUnboundedDepositStopsExactlyAtTheConfiguredLimit() {
        Set<VeinSearch.Cell> probed = new HashSet<>();
        var result = VeinSearch.connected(root, 32, false, cell -> {
            Assertions.assertThat(probed.add(cell)).isTrue();
            return true;
        });
        Assertions.assertThat(result).hasSize(32).doesNotHaveDuplicates().startsWith(root);
        Assertions.assertThat(probed).hasSize(31);
    }

    @Test void diagonalsBelongToTreeBranchesButNotOreVeins() {
        var branch = new VeinSearch.Cell(17, -62, 33);
        var disconnected = new VeinSearch.Cell(20, -62, 33);
        var matches = Set.of(branch, disconnected);
        Assertions.assertThat(VeinSearch.connected(root, 8, false, matches::contains)).containsExactly(root);
        Assertions.assertThat(VeinSearch.connected(root, 8, true, matches::contains)).containsExactly(root, branch);
    }

    @Test void aSingleBlockLimitDoesNotInspectNeighbors() {
        Assertions.assertThat(VeinSearch.connected(root, 1, true, cell -> {
            throw new AssertionError("Unexpected probe");
        })).containsExactly(root);
    }
}
