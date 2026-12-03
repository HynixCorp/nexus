package us.jcedeno.nexus.skyblock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RealmStoreTest {
    @TempDir
    Path directory;

    @Test
    void oneAtomicLedgerCommitsEscrowDebitMailAndReceiptAcrossProcessRestart() throws Exception {
        Path path = directory.resolve("nexus-skyblock.json");
        var grid = new PlotGrid(192, 256, 80);
        var realm = new RealmState(grid, "skyblock");
        var seller = UUID.randomUUID();
        var buyer = UUID.randomUUID();
        var island = new Island(seller, realm.allocate(), "winter", 1234);
        island.roster.put(buyer, Island.Role.MEMBER);
        island.home = grid.center(1);
        island.chunks.put("12:0", Map.of("COBBLESTONE", 10));
        realm.islands.put(island.id, island);
        realm.credit(buyer, 30);
        var offer = realm.offer(seller, 23, 1, "item", 2);
        realm.checkpoint(seller, "inventory-after-deposit");
        try (var store = new RealmStore(path)) {
            assertThat(store.load().get()).isNull();
            store.write(realm.snapshot()).get();
            assertThat(realm.purchase(buyer, offer.id(), 23, 20, 10)).isTrue();
            var snapshot = realm.snapshot();
            assertThat(realm.purchase(buyer, offer.id(), 23, 20, 10)).isFalse();
            island.chunks.clear();
            store.write(snapshot).get();
        }
        try (var store = new RealmStore(path)) {
            var restored = store.load().get();
            assertThat(restored.islands.get(island.id).role(buyer)).isEqualTo(Island.Role.MEMBER);
            assertThat(restored.islands.get(island.id).home).isEqualTo(grid.center(1));
            assertThat(restored.islands.get(island.id).count(org.bukkit.Material.COBBLESTONE)).isEqualTo(10);
            assertThat(restored.islands.get(island.id).nextReset).isEqualTo(1234);
            assertThat(restored.balance(buyer)).isEqualTo(7);
            assertThat(restored.balance(seller)).isEqualTo(23);
            assertThat(restored.listings).isEmpty();
            assertThat(restored.mail.get(buyer)).containsExactly("item");
            assertThat(restored.checkpoints.get(seller).inventory()).isEqualTo("inventory-after-deposit");
            assertThat(restored.audit).containsExactly(new RealmState.Audit(20, "auction_buy", buyer, seller, offer.id(), 23));
            assertThat(restored.purchase(buyer, offer.id(), 23, 30, 10)).isFalse();
        }
        try (var files = Files.list(directory)) {
            assertThat(files.map(Path::getFileName).toList()).containsExactly(path.getFileName());
        }
    }

    @Test
    void partialCurrentLedgersCannotResetWalletsOrIslandMembership() {
        var realm = new RealmState(new PlotGrid(192, 256, 80), "skyblock");
        var island = new Island(UUID.randomUUID(), realm.allocate(), "winter", 1234);
        realm.islands.put(island.id, island);
        var json = new com.google.gson.Gson().toJsonTree(realm).getAsJsonObject();
        var partial = json.deepCopy();
        partial.remove("wallets");
        assertThatThrownBy(() -> RealmStore.decode(partial)).hasMessage("Missing SkyBlock field wallets");
        json.getAsJsonObject("islands").getAsJsonObject(island.id.toString()).remove("roster");
        assertThatThrownBy(() -> RealmStore.decode(json)).hasMessage("Missing SkyBlock field roster");
    }

    @Test
    void staleQuotesAndInsufficientFundsLeaveEscrowIntactAndOnlySellerCanReclaimIt() {
        var realm = new RealmState(new PlotGrid(192, 256, 80), "skyblock");
        var seller = UUID.randomUUID();
        var buyer = UUID.randomUUID();
        var offer = realm.offer(seller, 19, 1, "escrow", 1);
        realm.credit(buyer, 18);
        assertThat(realm.offer(seller, 19, 1, "another", 1)).isNull();
        assertThat(realm.purchase(buyer, offer.id(), 18, 20, 20)).isFalse();
        assertThat(realm.purchase(buyer, offer.id(), 19, 20, 20)).isFalse();
        assertThat(realm.purchase(seller, offer.id(), 19, 20, 20)).isFalse();
        assertThat(realm.cancel(buyer, offer.id(), 20, 20)).isFalse();
        assertThat(realm.balance(buyer)).isEqualTo(18);
        assertThat(realm.balance(seller)).isZero();
        assertThat(realm.mail).isEmpty();
        assertThat(realm.cancel(seller, offer.id(), 20, 20)).isTrue();
        assertThat(realm.cancel(seller, offer.id(), 20, 20)).isFalse();
        assertThat(realm.mail.get(seller)).containsExactly("escrow");
    }

    @Test
    void addsMarketStateWhenMigratingOldLedgersAndRejectsUnknownSchemas() {
        var old = JsonParser.parseString("""
            {"version":1,"grid":{"spacing":192,"columns":256,"surface":80},"world":"skyblock","nextSlot":2,
             "wallets":{"e533a50c-b3f5-4cca-a19d-c4688cadc40d":99}}
            """).getAsJsonObject();
        var migrated = RealmStore.decode(old);
        assertThat(migrated.version).isEqualTo(RealmState.VERSION);
        assertThat(migrated.nextSlot).isEqualTo(2);
        assertThat(migrated.balance(UUID.fromString("e533a50c-b3f5-4cca-a19d-c4688cadc40d"))).isEqualTo(99);
        assertThat(migrated.listings).isEmpty();
        assertThat(migrated.nextCheckpoint).isEqualTo(1);
        old.addProperty("version", 99);
        assertThatThrownBy(() -> RealmStore.decode(old)).isInstanceOf(IllegalStateException.class)
            .hasMessage("Unsupported SkyBlock data version 99");
    }
}
