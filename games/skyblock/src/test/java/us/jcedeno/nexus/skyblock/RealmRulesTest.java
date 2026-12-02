package us.jcedeno.nexus.skyblock;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Month;
import java.util.Map;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;

final class RealmRulesTest {
    @RegisterExtension
    final PaperExtension paper = new PaperExtension();

    private RealmConfig config;
    private Island island;

    @BeforeEach
    void configure() {
        var input = new InputStreamReader(getClass().getResourceAsStream("/config.yml"), StandardCharsets.UTF_8);
        config = RealmConfig.load(YamlConfiguration.loadConfiguration(input));
        island = new Island(UUID.randomUUID(), 1, "winter", 0);
    }

    @Test
    void ownerAndMemberProgressWhileCoopBuildsAndVisitorsOnlyEnterPublicIslands() {
        var member = UUID.randomUUID();
        var coop = UUID.randomUUID();
        var visitor = UUID.randomUUID();
        island.roster.put(member, Island.Role.MEMBER);
        island.roster.put(coop, Island.Role.COOP);
        assertThat(island.role(island.owner)).isEqualTo(Island.Role.OWNER);
        assertThat(island.role(member).progresses()).isTrue();
        assertThat(island.role(coop).progresses()).isFalse();
        assertThat(island.role(coop).builds()).isTrue();
        assertThat(island.admits(coop)).isTrue();
        assertThat(island.admits(visitor)).isFalse();
        island.visitors = true;
        assertThat(island.admits(visitor)).isTrue();
        assertThat(island.role(visitor).builds()).isFalse();
        assertThat(island.pvp).isFalse();
    }

    @Test
    void valuesCountExistingBlocksAndChallengesRequireBothProgressAndStandingMaterials() {
        island.chunks.put("1:1", Map.of("COBBLESTONE", 16, "CRAFTER", 1, "DIRT", 10_000));
        island.chunks.put("1:2", Map.of("COPPER_BULB", 2));
        assertThat(island.level(config)).isEqualTo(4);
        assertThat(island.count(Material.COPPER_BULB)).isEqualTo(2);
        var foundation = config.challenges().get("foundations");
        assertThat(foundation.met(island, config)).isFalse();
        island.placed = 10;
        assertThat(foundation.met(island, config)).isTrue();
        var redstone = config.challenges().get("redstone");
        assertThat(redstone.met(island, config)).isTrue();
        island.chunks.remove("1:1");
        assertThat(island.level(config)).isEqualTo(2);
        assertThat(redstone.met(island, config)).isFalse();
    }

    @Test
    void upgradesApplyWithoutResettingOtherTracksOrOneTimeReceipts() {
        var state = new RealmState(config.grid(), config.world());
        var tier = config.tier(RealmConfig.Upgrade.SIZE, 1);
        assertThat(state.debit(island.owner, tier.price())).isFalse();
        state.credit(island.owner, tier.price());
        assertThat(state.debit(island.owner, tier.price())).isTrue();
        island.upgrade(RealmConfig.Upgrade.SIZE);
        island.claims.add("challenge:foundations");
        island.warps.put("mine", config.grid().center(1));
        island.chunks.put("1:1", Map.of("COBBLESTONE", 10));
        island.reset(2, config.season(Month.APRIL), 1_000);
        assertThat(island.season).isEqualTo("spring");
        assertThat(island.radius(config)).isEqualTo(tier.value());
        assertThat(island.generator).isZero();
        assertThat(island.claims).containsExactly("challenge:foundations");
        assertThat(island.chunks).isEmpty();
        assertThat(island.warps).isEmpty();
        assertThat(island.nextReset).isEqualTo(1_000);
        assertThat(state.balance(island.owner)).isZero();
    }

    @Test
    void marketPlansNeverMutateInventoryBeforeSettlement() {
        var items = new MarketItems(new NamespacedKey("skyblock", "inventory_revision"));
        var player = paper.server().addPlayer();
        player.getInventory().setItem(0, ItemStack.of(Material.COBBLESTONE, 6));
        var withdrawal = items.extract(player, 2);
        assertThat(withdrawal[0].getAmount()).isEqualTo(4);
        assertThat(player.getInventory().getItem(0).getAmount()).isEqualTo(6);
        assertThat(items.extract(player, 8)).isNull();
        var delivery = items.insert(player, ItemStack.of(Material.COBBLESTONE, 64));
        assertThat(delivery[0].getAmount()).isEqualTo(64);
        assertThat(delivery[1].getAmount()).isEqualTo(6);
        assertThat(player.getInventory().getItem(1)).isNull();
    }

    @Test
    void trialAdmissionUsesOneConsistentUtcWindow() {
        var trial = config.trial();
        assertThat(trial.window(trial.period())).isEqualTo(1);
        assertThat(trial.active(trial.period())).isTrue();
        assertThat(trial.active(trial.period() + trial.open() - 1)).isTrue();
        assertThat(trial.active(trial.period() + trial.open())).isFalse();
    }
}
