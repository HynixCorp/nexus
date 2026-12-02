package us.jcedeno.nexus.prison;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;
import java.util.concurrent.atomic.AtomicBoolean;
import org.bukkit.Material;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockbukkit.mockbukkit.MockBukkit;
import us.jcedeno.nexus.core.persistence.SnapshotPrepareEvent;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.PaperExtension;

class PrisonPaperTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void authoritativeBreakCreditsOnceAndResetEvacuatesBeforeRebuilding() throws Exception {
        paper.server().addSimpleWorld("world");
        paper.enable(harness -> FakeNexusApi.install(harness, new FakeNexusApi.Context("prison",
            ServerKind.SERVER_KIND_PERSISTENT, 10, Optional.empty(), Map.of(
                "prison.mine.width", "3", "prison.mine.depth", "1", "prison.mine.depletion-percent", "10",
                "prison.mine.blocks-per-tick", "1", "prison.mine.top-y", "90")), true));
        var plugin = MockBukkit.loadSimple(PrisonPlugin.class);
        await(() -> plugin.realm != null);
        var p = paper.server().addPlayer("Rowan");
        await(() -> plugin.mines.current(p.getUniqueId()) != null);
        var shaft = plugin.mines.current(p.getUniqueId());
        assertThat(shaft.cycle.locked()).isFalse();
        var m = plugin.realm.players.get(p.getUniqueId());
        m.fortune = plugin.rules.maxUpgrade();
        plugin.pick(p, m);
        assertThat(p.getInventory().getItemInMainHand().getEnchantmentLevel(org.bukkit.enchantments.Enchantment.FORTUNE))
            .isEqualTo(m.fortune);
        var block = shaft.landing().clone().add(1, -1, 0).getBlock();
        assertThat(block.getType().isAir()).isFalse();
        new BlockBreakEvent(block, p).callEvent();
        new BlockBreakEvent(block, p).callEvent();
        assertThat(m.blocksMined).isOne();
        assertThat(m.bag).isEqualTo(1 + m.fortune);
        assertThat(block.getType()).isEqualTo(Material.AIR);
        p.teleport(block.getLocation());
        var deny = new AtomicBoolean(true);
        paper.server().getPluginManager().registerEvents(new Listener() {
            @EventHandler public void evacuate(PlayerTeleportEvent e) {
                if (e.getPlayer() == p && deny.get()) e.setCancelled(true);
            }
        }, plugin);
        paper.server().getScheduler().performOneTick();
        assertThat(shaft.cycle.cursor()).isZero();
        assertThat(p.getLocation().getBlock()).isEqualTo(block);
        deny.set(false);
        await(() -> p.getLocation().toVector().equals(shaft.landing().toVector()));
        assertThat(shaft.cycle.locked()).isTrue();
        assertThat(p.getLocation().toVector()).isEqualTo(shaft.landing().toVector());
        new BlockBreakEvent(block, p).callEvent();
        assertThat(m.blocksMined).isOne();
        await(() -> !shaft.cycle.locked());
        assertThat(block.getType().isAir()).isFalse();
    }

    @Test void snapshotHandlerPersistsPendingLedgerWhilePaperIsRunning() throws Exception {
        paper.server().addSimpleWorld("world");
        paper.enable(harness -> FakeNexusApi.install(harness, new FakeNexusApi.Context("prison",
            ServerKind.SERVER_KIND_PERSISTENT, 10, Optional.empty(), Map.of(
                "prison.mine.width", "3", "prison.mine.depth", "1", "prison.mine.top-y", "90")), true));
        var plugin = MockBukkit.loadSimple(PrisonPlugin.class);
        await(() -> plugin.realm != null);
        var player = paper.server().addPlayer("Rowan");
        var miner = plugin.realm.players.get(player.getUniqueId());
        miner.balance = 91;
        plugin.realm.changed(miner);

        var event = mock(SnapshotPrepareEvent.class);
        doAnswer(call -> {
            Supplier<? extends CompletionStage<?>> checkpoint = call.getArgument(0);
            checkpoint.get().toCompletableFuture().get(5, TimeUnit.SECONDS);
            return null;
        }).when(event).flush(any());
        plugin.prepareSnapshot(event);

        var reader = new RealmStore(plugin.getDataFolder().toPath().resolve("realm.json"), plugin.getLogger());
        try {
            assertThat(reader.load().join().players.get(player.getUniqueId()).balance).isEqualTo(91);
        } finally {
            reader.close(null);
        }
    }

    private void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            paper.server().getScheduler().performOneTick();
            Thread.sleep(2);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
