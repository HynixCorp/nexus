package us.jcedeno.nexus.cosmetics;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.cosmetics.Catalog.Slot;
import us.jcedeno.nexus.cosmetics.OwnershipProvider.Snapshot;
import us.jcedeno.nexus.proto.v1.EconomyEntitlements;
import us.jcedeno.nexus.testing.PaperExtension;

class LoadoutsTest {
    @RegisterExtension static final PaperExtension PAPER = new PaperExtension();
    private final UUID player = UUID.randomUUID();
    private final PendingProvider provider = new PendingProvider();
    private final ArrayDeque<Runnable> worker = new ArrayDeque<>();
    private final ArrayDeque<Runnable> main = new ArrayDeque<>();
    private final ArrayList<Throwable> failures = new ArrayList<>();
    private final Loadouts cache = new Loadouts(provider, worker::add, main::add, failures::add);

    @Test
    void joinsOffThreadAndCoalescesInvalidationsWithoutReusingStaleState() {
        var catalog = Catalog.load(CatalogTest.yaml());
        cache.join(player);
        assertThat(provider.reads).isEmpty();
        assertThat(cache.snapshot(player)).isNull();
        worker.remove().run();
        provider.reads.remove().complete(withEmbers());
        assertThat(cache.snapshot(player)).isNull();
        main.remove().run();
        assertThat(cache.equipped(player, catalog, Slot.KILL_EFFECT).id()).isEqualTo("ember-burst");

        cache.refresh(player, true);
        cache.refresh(player, true);
        cache.refresh(player, true);
        assertThat(cache.snapshot(player)).isNull();
        worker.remove().run();
        provider.reads.remove().complete(withEmbers());
        main.remove().run();
        assertThat(cache.snapshot(player)).isNull();
        assertThat(worker).hasSize(1);
        worker.remove().run();
        provider.reads.remove().complete(new Snapshot(Set.of(), withEmbers().equipped(),
            EconomyEntitlements.newBuilder().addPremiumSeasonIds("season-1").build()));
        main.remove().run();
        assertThat(cache.equipped(player, catalog, Slot.KILL_EFFECT)).isNull();
        assertThat(cache.snapshot(player).entitlements().getPremiumSeasonIdsList()).containsExactly("season-1");
    }

    @Test
    void discardsReadsFromAnEarlierConnectionAndClearsOnReadFailure() {
        cache.join(player);
        worker.remove().run();
        var old = provider.reads.remove();
        cache.quit(player);
        cache.join(player);
        worker.remove().run();
        var current = provider.reads.remove();
        old.complete(withEmbers());
        main.remove().run();
        assertThat(cache.snapshot(player)).isNull();
        current.complete(withEmbers());
        main.remove().run();
        assertThat(cache.snapshot(player)).isNotNull();

        cache.refresh(player, false);
        worker.remove().run();
        var error = new IllegalStateException("economy unavailable");
        provider.reads.remove().completeExceptionally(error);
        main.remove().run();
        assertThat(cache.snapshot(player)).isNull();
        assertThat(failures).containsExactly(error);
    }

    @Test
    void equipsOnlyOwnedItemsAndReconcilesAfterAFailedMutation() {
        var catalog = Catalog.load(CatalogTest.yaml());
        var closed = new ArrayList<Loadouts.Change>();
        cache.join(player);
        worker.remove().run();
        provider.reads.remove().complete(withEmbers());
        main.remove().run();
        cache.change(player, catalog.find("starlight"), true, closed::add);
        cache.change(player, catalog.find("ember-burst"), false, closed::add);
        cache.change(player, catalog.find("ember-burst"), false, closed::add);
        assertThat(closed).containsExactly(Loadouts.Change.LOCKED, Loadouts.Change.BUSY);
        assertThat(provider.changes).isEmpty();
        worker.remove().run();
        provider.changes.remove().completeExceptionally(new IllegalStateException("response lost"));
        worker.remove().run();
        provider.reads.remove().complete(new Snapshot(withEmbers().owned(), Map.of(), EconomyEntitlements.getDefaultInstance()));
        main.remove().run();
        assertThat(closed).endsWith(Loadouts.Change.UNAVAILABLE);
        assertThat(cache.equipped(player, catalog, Slot.KILL_EFFECT)).isNull();
    }

    private static Snapshot withEmbers() {
        return new Snapshot(Set.of("ember-burst"), Map.of("kill_effect", "ember-burst"), EconomyEntitlements.getDefaultInstance());
    }

    private static final class PendingProvider implements OwnershipProvider {
        final ArrayDeque<CompletableFuture<Snapshot>> reads = new ArrayDeque<>();
        final ArrayDeque<CompletableFuture<Void>> changes = new ArrayDeque<>();

        @Override
        public CompletableFuture<Snapshot> read(UUID player) {
            var future = new CompletableFuture<Snapshot>();
            reads.add(future);
            return future;
        }

        @Override
        public CompletableFuture<Void> change(UUID player, Catalog.Item item, boolean equip) {
            var future = new CompletableFuture<Void>();
            changes.add(future);
            return future;
        }
    }
}
