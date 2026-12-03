package us.jcedeno.nexus.races;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.core.status.ServerContext;
import us.jcedeno.nexus.races.RaceRecords.Storage;
import us.jcedeno.nexus.races.RaceRecords.Value;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class RaceRecordsTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    @TempDir Path directory;

    @Test
    void minimumPersistsAcrossStoreInstancesAndIsScopedToCourse() throws Exception {
        UUID player = UUID.randomUUID();
        var context = mock(ServerContext.class);
        when(context.setting("races.seed")).thenReturn(Optional.of("17"));
        var yaml = MatchDriver.yaml(getClass(), "config.yml");
        var original = RaceSettings.load(yaml, context);
        try (var records = RaceRecords.open(null, directory, original)) {
            assertThat(records.record(player, 4200).get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(records.record(player, 4300).get(2, TimeUnit.SECONDS)).isFalse();
            var slow = records.record(player, 3900);
            var fast = records.record(player, 3600);
            CompletableFuture.allOf(slow, fast).get(2, TimeUnit.SECONDS);
        }
        try (var reopened = RaceRecords.open(null, directory, original)) {
            assertThat(reopened.best(player).get(2, TimeUnit.SECONDS)).isEqualTo(3600);
        }
        when(context.setting("races.seed")).thenReturn(Optional.of("18"));
        try (var other = RaceRecords.open(null, directory, RaceSettings.load(yaml, context))) {
            assertThat(other.best(player).get(2, TimeUnit.SECONDS)).isZero();
        }
    }

    @Test
    void belowFloorLegacyTimeCanBeReplacedAtTheFloor() {
        UUID player = UUID.randomUUID();
        var store = mock(Storage.class);
        when(store.read(player)).thenReturn(CompletableFuture.completedFuture(new Value(17, 4)));
        when(store.write(player, 2000, 4)).thenAnswer(call -> CompletableFuture.completedFuture(null));
        try (var records = new RaceRecords(store, 2000)) {
            assertThat(records.best(player).join()).isZero();
            assertThat(records.record(player, 1999).join()).isFalse();
            assertThat(records.record(player, 2000).join()).isTrue();
        }
    }

    @Test
    void versionConflictNeverOverwritesAConcurrentFasterRemoteTime() {
        UUID player = UUID.randomUUID();
        var store = mock(Storage.class);
        when(store.read(player)).thenReturn(CompletableFuture.completedFuture(new Value(4000, 2)))
            .thenReturn(CompletableFuture.completedFuture(new Value(2500, 3)));
        when(store.write(player, 3000, 2)).thenReturn(CompletableFuture.failedFuture(new IllegalStateException("conflict")));
        try (var records = new RaceRecords(store, 2000)) {
            assertThat(records.record(player, 3000).join()).isFalse();
            assertThat(records.best(player).join()).isEqualTo(2500);
        }
    }
}
