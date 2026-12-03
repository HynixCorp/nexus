package us.jcedeno.nexus.prison;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.testing.PaperExtension;

class PrisonTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    @TempDir Path directory;
    final Realm realm = new Realm();
    Rules rules;
    UUID id;
    Realm.Miner miner;

    @BeforeEach void loadRules() throws Exception {
        try (var reader = new InputStreamReader(getClass().getResourceAsStream("/config.yml"), StandardCharsets.UTF_8)) {
            rules = Rules.load(YamlConfiguration.loadConfiguration(reader), Map.of());
        }
        var player = paper.server().addPlayer("Avery");
        id = player.getUniqueId();
        miner = realm.join(id, player.getName());
    }

    @Test void resetLocksUntilLastWriteAndFiresOnEitherThreshold() {
        var cycle = new ResetCycle(12, 10, 100, 60);
        for (int i = 0; i < 12; i++) {
            assertThat(cycle.locked()).isTrue();
            assertThat(cycle.cursor()).isEqualTo(i);
            cycle.wrote(i);
        }
        assertThat(cycle.locked()).isFalse();
        for (int i = 0; i < 5; i++) cycle.mined();
        assertThat(cycle.beginIfDue(110)).isFalse();
        cycle.mined();
        assertThat(cycle.beginIfDue(110)).isTrue();
        assertThat(cycle.beginIfDue(999)).isFalse();
        for (int i = 0; i < 12; i++) cycle.wrote(200);
        assertThat(cycle.beginIfDue(299)).isFalse();
        assertThat(cycle.beginIfDue(300)).isTrue();
    }

    @Test void prestigeConsumesAllTwentyFiveStepsAndOnlyKeepsLifetimeProgress() {
        miner.balance = rules.rankBase() * 325L - 1;
        for (int i = 0; i < 24; i++) realm.rankup(miner, rules);
        assertThatThrownBy(() -> realm.rankup(miner, rules)).hasMessage("funds");
        assertThatThrownBy(() -> realm.prestige(id)).hasMessage("need-z");
        miner.balance++;
        realm.rankup(miner, rules);
        assertThat(miner.balance).isZero();
        assertThatThrownBy(() -> realm.rankup(miner, rules)).hasMessage("last-rank");
        miner.bag = miner.efficiency = miner.deed = 1;
        var lot = realm.list(id, 1, 5, rules);
        assertThatThrownBy(() -> realm.prestige(id)).hasMessage("open-lots");
        realm.take(id, lot.id(), rules, true);
        realm.prestige(id);
        assertThat(miner.prestige).isOne();
        assertThat(miner.rankups).isEqualTo(25);
        assertThat(miner.sessions).isOne();
        assertThat(miner.rank + miner.bag + miner.efficiency + miner.deed).isZero();
    }

    @Test void upgradesAffectOnlyEarnedSalesAndBoundedProcs() {
        miner.balance = rules.upgradeBase() * 3L;
        realm.upgrade(miner, Realm.Upgrade.FORTUNE, rules);
        realm.upgrade(miner, Realm.Upgrade.MULTIPLIER, rules);
        realm.upgrade(miner, Realm.Upgrade.WIND, rules);
        assertThat(miner.balance).isZero();
        assertThat(rules.windProc(miner.wind, 4)).isTrue();
        assertThat(rules.windProc(miner.wind, 5)).isFalse();
        assertThat(rules.windProc(0, 0)).isFalse();
        realm.mine(miner, 2, rules);
        assertThat(miner.bag).isEqualTo(6);
        assertThat(realm.sell(miner, rules)).isEqualTo(36);
        miner.autosell = true;
        realm.mine(miner, 2, rules);
        assertThat(miner.balance).isEqualTo(72);
        assertThat(miner.blocksMined).isEqualTo(2);
        assertThat(miner.bag).isZero();
        miner.autosell = false;
        miner.bag = rules.capacity();
        assertThatThrownBy(() -> realm.mine(miner, 0, rules)).hasMessage("full");
        assertThat(miner.blocksMined).isEqualTo(2);
    }

    @Test void saleEscrowCannotBeBoughtTwiceOrPartiallyPaid() {
        var buyerId = UUID.randomUUID();
        var buyer = realm.join(buyerId, "Kai");
        miner.bag = 12;
        var lot = realm.list(id, 8, 25, rules);
        assertThat(miner.bag).isEqualTo(4);
        assertThatThrownBy(() -> realm.take(id, lot.id(), rules, false)).hasMessage("lot-unavailable");
        assertThatThrownBy(() -> realm.take(buyerId, lot.id(), rules, false)).hasMessage("funds");
        buyer.balance = 25;
        buyer.bag = rules.capacity();
        assertThatThrownBy(() -> realm.take(buyerId, lot.id(), rules, false)).hasMessage("full");
        assertThat(buyer.balance).isEqualTo(25);
        assertThat(miner.balance).isZero();
        assertThat(realm.sales).isEmpty();
        buyer.bag = 0;
        realm.take(buyerId, lot.id(), rules, false);
        assertThatThrownBy(() -> realm.take(buyerId, lot.id(), rules, false)).hasMessage("lot-unavailable");
        assertThat(buyer.balance).isZero();
        assertThat(buyer.bag).isEqualTo(8);
        assertThat(miner.balance).isEqualTo(25);
        assertThat(realm.sales).singleElement().satisfies(s -> assertThat(s.buyer()).isEqualTo(buyerId));
    }

    @Test void migratesAndFinalFlushOrdersAfterPendingCheckpoint() throws Exception {
        Path path = directory.resolve("realm.json");
        Files.writeString(path, """
            {"version":1,"players":{"%s":{"name":"Avery","balance":42,"rank":3,"bag":8,"blocksMined":27}}}
            """.formatted(id));
        var first = new RealmStore(path, Logger.getAnonymousLogger());
        var migrated = first.load().join();
        assertThat(migrated.version).isEqualTo(2);
        first.checkpoint(migrated);
        var lot = migrated.list(id, 4, 2, rules);
        var buyerId = UUID.randomUUID();
        migrated.join(buyerId, "Kai").balance = 2;
        migrated.take(buyerId, lot.id(), rules, false);
        migrated.list(id, 3, 123, rules);
        first.close(migrated);
        var second = new RealmStore(path, Logger.getAnonymousLogger());
        var restored = second.load().join();
        var saved = restored.players.get(id);
        assertThat(saved.balance).isEqualTo(44);
        assertThat(saved.bag).isEqualTo(1);
        assertThat(saved.rank).isEqualTo(3);
        assertThat(saved.blocksMined).isEqualTo(27);
        assertThat(restored.listings).containsOnlyKeys(2L);
        assertThat(restored.nextListing).isEqualTo(3);
        assertThat(restored.sales).hasSize(1);
        assertThat(restored.players.get(buyerId).bag).isEqualTo(4);
        second.close(restored);
    }

    @Test void snapshotsKeepExchangeAndActivityReceiptsWithBothBalances() {
        var path = directory.resolve("realm.json");
        var buyerId = UUID.randomUUID();
        var buyer = realm.join(buyerId, "Kai");
        var minimum = java.time.Duration.ofMinutes(rules.sessionMinutes()).toNanos();
        realm.join(id, "Avery"); // Reconnects keep local join stats but cannot qualify as play.
        assertThat(realm.recordActiveSession(miner, minimum - 1, 100, rules)).isFalse();
        realm.mine(miner, 0, rules);
        assertThat(realm.recordActiveSession(miner, minimum, 100, rules)).isTrue();
        assertThat(realm.recordActiveSession(miner, minimum * 2, 100, rules)).isFalse();
        buyer.balance = 25;
        var lot = realm.list(id, 1, 25, rules);
        var store = new RealmStore(path, Logger.getAnonymousLogger());
        store.checkpointForSnapshot(realm).join();
        realm.take(buyerId, lot.id(), rules, false);
        store.checkpointForSnapshot(realm).join();
        store.close(realm);

        var opened = new RealmStore(path, Logger.getAnonymousLogger());
        var restored = opened.load().join();
        try {
            assertThat(restored.listings).isEmpty();
            assertThat(restored.sales).singleElement().satisfies(sale -> assertThat(sale.lot()).isEqualTo(lot));
            var seller = restored.players.get(id);
            assertThat(seller.balance).isEqualTo(25);
            assertThat(seller.bag).isZero();
            assertThat(restored.players.get(buyerId).balance).isZero();
            assertThat(restored.players.get(buyerId).bag).isOne();
            assertThat(restored.recordActiveSession(seller, minimum, 100, rules)).isFalse();
            assertThat(restored.recordActiveSession(seller, minimum, 101, rules)).isTrue();
        } finally {
            opened.close(restored);
        }
    }

    @Test void missingBalanceCannotSilentlyResetMiner() throws Exception {
        var path = directory.resolve("realm.json");
        var json = new com.google.gson.Gson().toJsonTree(realm).getAsJsonObject();
        json.getAsJsonObject("players").getAsJsonObject(id.toString()).remove("balance");
        Files.writeString(path, json.toString());
        var store = new RealmStore(path, Logger.getAnonymousLogger());
        try {
            assertThatThrownBy(() -> store.load().join()).hasRootCauseMessage("Missing miner field balance");
        } finally {
            store.close(null);
        }
        assertThat(Files.readString(path)).isEqualTo(json.toString());
    }

    @Test void refusesUnknownSchemaWithoutReplacingSave() throws Exception {
        var path = directory.resolve("realm.json");
        var bytes = "{\"version\":300}";
        Files.writeString(path, bytes);
        var store = new RealmStore(path, Logger.getAnonymousLogger());
        assertThatThrownBy(() -> store.load().join()).hasRootCauseMessage("Unknown Prison schema 300");
        store.close(null);
        assertThat(Files.readString(path)).isEqualTo(bytes);
    }
}
