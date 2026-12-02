package us.jcedeno.nexus.client.roles;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class PlayerRoleDirectoryTest {
    private static final UUID ALEX = UUID.fromString("4eb0052e-59c2-440a-aa2b-b8559ad187eb");
    private static final UUID SAM = UUID.fromString("0f2c3a6e-1d1b-4b8e-9a0f-2b7e8f1d9c33");

    private final List<CompletableFuture<Map<String, List<String>>>> reads = new ArrayList<>();
    private final List<List<String>> requested = new ArrayList<>();
    private final List<String> changes = new ArrayList<>();
    private final AtomicLong clock = new AtomicLong();
    private final PlayerRoleDirectory directory = new PlayerRoleDirectory(uuids -> {
        requested.add(uuids);
        var read = new CompletableFuture<Map<String, List<String>>>();
        reads.add(read);
        return read;
    }, (player, roles) -> changes.add(player + "=" + roles), clock::get);

    @Test void appliesReadRolesAndReportsOnlyChanges() {
        directory.track(ALEX);

        var refreshed = directory.refresh(ALEX);
        reads.getFirst().complete(Map.of(ALEX.toString(), List.of("moderator", "host")));

        assertThat(refreshed).isCompletedWithValue(List.of("moderator", "host"));
        assertThat(directory.roles(ALEX)).containsExactly("moderator", "host");
        directory.refresh(ALEX);
        reads.get(1).complete(Map.of(ALEX.toString(), List.of("moderator", "host")));
        assertThat(changes).containsExactly(ALEX + "=[moderator, host]");
    }

    @Test void anOvertakenReplyCannotRestoreStaleRoles() {
        directory.track(ALEX);
        directory.refresh(ALEX);
        directory.refresh(ALEX);

        reads.get(1).complete(Map.of(ALEX.toString(), List.of()));
        reads.get(0).complete(Map.of(ALEX.toString(), List.of("admin")));

        assertThat(directory.roles(ALEX)).isEmpty();
        assertThat(changes).isEmpty();
    }

    @Test void loginRolesUseTheTicketTakenBeforeTheRequest() {
        directory.track(ALEX);
        long login = directory.ticket();
        directory.refresh(ALEX);
        reads.getFirst().complete(Map.of(ALEX.toString(), List.of("helper")));

        assertThat(directory.apply(ALEX, List.of(), login)).isFalse();
        assertThat(directory.roles(ALEX)).containsExactly("helper");
    }

    @Test void readsForAForgottenOrRejoinedPlayerAreDropped() {
        directory.track(ALEX);
        directory.refresh(ALEX);
        directory.forget(ALEX);
        reads.getFirst().complete(Map.of(ALEX.toString(), List.of("owner")));
        assertThat(directory.tracked(ALEX)).isFalse();

        directory.track(ALEX);
        long beforeRejoin = 0;
        assertThat(directory.apply(ALEX, List.of("owner"), beforeRejoin)).isFalse();
        assertThat(directory.roles(ALEX)).isEmpty();
        assertThat(changes).isEmpty();
    }

    @Test void failedReadsKeepThePreviousRoles() {
        directory.track(ALEX);
        directory.refresh(ALEX);
        reads.getFirst().complete(Map.of(ALEX.toString(), List.of("builder")));

        var failed = directory.refresh(ALEX);
        reads.get(1).completeExceptionally(new IllegalStateException("control plane down"));

        assertThat(failed).isCompletedExceptionally();
        assertThat(directory.roles(ALEX)).containsExactly("builder");
    }

    @Test void refreshAllBatchesTrackedPlayersAndTreatsAbsentOnesAsRoleless() {
        List<UUID> players = IntStream.range(0, PlayerRoleDirectory.BATCH_SIZE + 5)
            .mapToObj(i -> new UUID(7, i)).toList();
        players.forEach(directory::track);
        directory.apply(players.getFirst(), List.of("media"), directory.ticket());

        directory.refreshAll(players);
        directory.refreshAll(List.of(SAM));

        assertThat(requested).hasSize(2);
        assertThat(requested.get(0)).hasSize(PlayerRoleDirectory.BATCH_SIZE);
        assertThat(requested.get(1)).hasSize(5);
        reads.get(0).complete(Map.of());
        assertThat(directory.roles(players.getFirst())).isEmpty();
    }

    @Test void retainForgetsDepartedPlayersAfterTheGracePeriod() {
        directory.track(ALEX);
        directory.track(SAM);
        clock.set(Duration.ofSeconds(10).toNanos());

        directory.retain(List.of(ALEX), Duration.ofSeconds(30));
        assertThat(directory.trackedPlayers()).containsExactlyInAnyOrder(ALEX, SAM);

        clock.set(Duration.ofSeconds(31).toNanos());
        directory.retain(List.of(ALEX), Duration.ofSeconds(30));
        assertThat(directory.trackedPlayers()).containsExactly(ALEX);
    }
}
