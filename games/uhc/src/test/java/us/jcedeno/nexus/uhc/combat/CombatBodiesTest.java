package us.jcedeno.nexus.uhc.combat;

import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class CombatBodiesTest {
    @Test void interruptedRecoveryRetainsHealthAndInventoryWithoutAnotherBody() {
        var bodies = new CombatBodies();
        var player = UUID.randomUUID();
        var snapshot = mock(PlayerSnapshot.class);
        var world = mock(World.class);
        var origin = new Location(world, 12, 65, 10);
        var destination = new Location(world, 0, 70, 0);

        bodies.disconnect(player, snapshot, 13, origin, false, Component.empty());
        var firstArrival = bodies.recover(player);
        assertThat(firstArrival.snapshot()).isSameAs(snapshot);
        assertThat(firstArrival.location()).isEqualTo(origin);
        assertThat(firstArrival.health()).isEqualTo(13);

        bodies.disconnect(player, firstArrival.snapshot(), firstArrival.health(), destination, false, Component.empty());
        var secondArrival = bodies.recover(player);
        assertThat(secondArrival.snapshot()).isSameAs(snapshot);
        assertThat(secondArrival.location()).isEqualTo(destination);
        assertThat(secondArrival.health()).isEqualTo(13);
        assertThat(bodies.recover(player)).isNull();
    }

    @Test void eliminationTransfersTheSnapshotExactlyOnce() {
        var bodies = new CombatBodies();
        var player = UUID.randomUUID();
        var snapshot = mock(PlayerSnapshot.class);
        var origin = new Location(mock(World.class), 12, 65, 10);
        bodies.disconnect(player, snapshot, 13, origin, false, Component.empty());

        assertThat(bodies.eliminate(player)).isSameAs(snapshot);
        assertThat(bodies.eliminate(player)).isNull();
        assertThat(bodies.recover(player)).isNull();
    }
}
