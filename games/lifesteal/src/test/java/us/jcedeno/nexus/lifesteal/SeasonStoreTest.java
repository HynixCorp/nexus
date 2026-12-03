package us.jcedeno.nexus.lifesteal;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.core.persistence.SnapshotPrepareEvent;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SeasonStoreTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    @TempDir Path data;

    @Test void restartRestoresOfflineMembersClaimsEscrowAndCooldowns() {
        var a = paper.server().addPlayer("Miner");
        var b = paper.server().addPlayer("Ranger");
        var owner = a.getUniqueId();
        var target = b.getUniqueId();
        Path file = data.resolve("season.json");
        var failures = new ArrayList<Throwable>();
        try (var db = new SeasonStore(file, failures::add)) {
            var s = db.open("winter", 1, 9999).join();
            s.join(owner, a.getName(), 2, 1);
            s.join(target, b.getName(), 1, 1);
            s.claims.add(new Season.Claim(owner, a.getWorld().getUID(), -1, 4, 9, 3, 99, 17, Set.of(target)));
            s.bounties.put(target, 7);
            db.save(s);
            s.death(target, owner, false, 2, 8000, 10, 0);
            s.bounties.put(owner, 15);
            db.save(s);
        }
        assertThat(failures).isEmpty();
        try (var db = new SeasonStore(file, failures::add)) {
            var s = db.open("winter", 40, 80).join();
            assertThat(s.starts).isOne();
            assertThat(s.members.get(target).hearts).isZero();
            assertThat(s.members.get(owner).purse).isEqualTo(7);
            assertThat(s.bounties).containsEntry(owner, 15);
            assertThat(s.claims.getFirst().allows(target)).isTrue();
            assertThat(s.revive(owner, target, 1, 3)).isTrue();
            assertThat(s.death(owner, target, false, 4, 8000, 10, 0).credited()).isFalse();
        }
    }

    @Test void snapshotHandlerCommitsTheLatestSeasonAfterQueuedWrites() throws Exception {
        Path file = data.resolve("season.json");
        UUID player = UUID.randomUUID();
        try (var live = new SeasonStore(file, ex -> fail("write failed", ex));
             var reader = new SeasonStore(file, ex -> fail("read failed", ex))) {
            // MockBukkit cannot subclass the final plugin. Use its real handler with a real writer.
            var plugin = mock(LifestealPlugin.class);
            var store = LifestealPlugin.class.getDeclaredField("store");
            store.setAccessible(true);
            store.set(plugin, live);
            var season = live.open("winter", 1, 9999).join();
            plugin.season = season;
            when(plugin.ready()).thenReturn(true);

            season.join(player, "Miner", 10, 1);
            live.save(season);
            season.members.get(player).hearts = 3;
            season.bounties.put(player, 15);

            var event = mock(SnapshotPrepareEvent.class);
            doAnswer(call -> {
                Supplier<? extends CompletionStage<?>> checkpoint = call.getArgument(0);
                checkpoint.get().toCompletableFuture().get(5, TimeUnit.SECONDS);
                return null;
            }).when(event).flush(any());
            doCallRealMethod().when(plugin).prepareSnapshot(event);
            plugin.prepareSnapshot(event);

            var restored = reader.open("winter", 1, 9999).join();
            assertThat(restored.members.get(player).hearts).isEqualTo(3);
            assertThat(restored.bounties).containsEntry(player, 15);
        }
    }

    @Test void partialCurrentLedgersCannotResetHeartsOrTheRoster() throws Exception {
        Path file = data.resolve("season.json");
        try (var db = new SeasonStore(file, ex -> fail("write failed", ex))) {
            var season = db.open("winter", 1, 99).join();
            var id = UUID.randomUUID();
            season.join(id, "Ranger", 7, 1);
            var json = new com.google.gson.Gson().toJsonTree(season).getAsJsonObject();
            json.getAsJsonObject("members").getAsJsonObject(id.toString()).remove("hearts");
            Files.writeString(file, json.toString());
            assertThatThrownBy(() -> db.open("winter", 1, 99).join()).hasRootCauseMessage("Missing season field hearts");
            json.remove("members");
            Files.writeString(file, json.toString());
            assertThatThrownBy(() -> db.open("winter", 1, 99).join()).hasRootCauseMessage("Missing season field members");
            assertThat(Files.readString(file)).isEqualTo(json.toString());
        }
    }

    @Test void migrateVersionOneAndRefuseFutureOrMismatchedLedger() throws Exception {
        Path file = data.resolve("season.json");
        Files.writeString(file, "{\"version\":1,\"id\":\"winter\",\"starts\":1,\"ends\":99}");
        try (var db = new SeasonStore(file, ex -> fail("write failed", ex))) {
            var s = db.open("winter", 10, 20).join();
            assertThat(s.version).isEqualTo(2);
            assertThat(s.chambers).isEmpty();
            db.save(s);
        }
        try (var db = new SeasonStore(file, ex -> fail("write failed", ex))) {
            assertThatThrownBy(() -> db.open("summer", 10, 20).join()).hasRootCauseMessage(
                "Season ledger mismatch. Restore the matching realm and configuration.");
            Files.writeString(file, "{\"version\":3}");
            assertThatThrownBy(() -> db.open("winter", 1, 99).join()).hasRootCauseMessage("Unsupported ledger version 3");
        }
        assertThat(Files.readString(file)).isEqualTo("{\"version\":3}");
    }
}
