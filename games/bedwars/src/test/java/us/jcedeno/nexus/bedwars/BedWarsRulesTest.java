package us.jcedeno.nexus.bedwars;

import static org.assertj.core.api.Assertions.assertThat;
import static us.jcedeno.nexus.bedwars.ShopCatalog.*;
import static us.jcedeno.nexus.bedwars.ShopTransaction.Result.*;

import java.time.LocalDate;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class BedWarsRulesTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void aFullInventoryCannotLoseCurrencyToAFailedPurchase() {
        paper.server().addSimpleWorld("lobby");
        var player = paper.server().addPlayer("Buyer");
        var inventory = player.getInventory();
        for (int index = 0; index < 36; index++) inventory.setItem(index, ItemStack.of(Material.COBBLESTONE, 64));
        inventory.setItem(0, ItemStack.of(Material.IRON_INGOT, 5));
        var wool = ItemStack.of(Material.RED_WOOL, 16);
        assertThat(ShopTransaction.purchase(inventory, Material.IRON_INGOT, 6, wool, null)).isEqualTo(FUNDS);
        assertThat(ShopTransaction.purchase(inventory, Material.IRON_INGOT, 4, wool, null)).isEqualTo(SPACE);
        assertThat(inventory.getItem(0)).isEqualTo(ItemStack.of(Material.IRON_INGOT, 5));

        inventory.setItem(0, ItemStack.of(Material.IRON_INGOT, 4));
        assertThat(ShopTransaction.purchase(inventory, Material.IRON_INGOT, 4, wool, null)).isEqualTo(OK);
        assertThat(inventory.getItem(0)).isEqualTo(wool);
    }

    @Test void woolUsesTeamColourAndShopUsesYamlPricesAndMutatorLocks() {
        var catalog = catalog();
        var wool = catalog.find("wool");
        assertThat(wool.price()).isEqualTo(4);
        assertThat(wool.currency()).isEqualTo(Currency.IRON);
        assertThat(wool.material(ArenaPlan.Colour.AQUA)).isEqualTo(Material.CYAN_WOOL);
        var mace = catalog.find("mace");
        var release = settings(Map.of("bedwars.mutator", "mace-mayhem")).mutator();
        assertThat(mace.available(release, 1319)).isFalse();
        assertThat(mace.available(release, 1320)).isTrue();
        assertThat(mace.available(settings(Map.of("bedwars.mutator", "wind-rush")).mutator(), 2400)).isFalse();
    }

    @Test void upgradesAndTrapsSpendTheCorrectTierAndCommitOnlyAfterPayment() {
        var catalog = catalog();
        var team = new TeamProgress();
        var reinforcement = catalog.upgrades.get(Upgrade.REINFORCED);
        assertThat(team.upgrade(Upgrade.REINFORCED, reinforcement, BedWarsSettings.Mode.FOURS, diamonds -> {
            assertThat(diamonds).isEqualTo(5);
            return FUNDS;
        })).isEqualTo(FUNDS);
        assertThat(team.level(Upgrade.REINFORCED)).isZero();
        assertThat(team.upgrade(Upgrade.REINFORCED, reinforcement, BedWarsSettings.Mode.FOURS, diamonds -> OK)).isEqualTo(OK);
        assertThat(reinforcement.price(BedWarsSettings.Mode.FOURS, team.level(Upgrade.REINFORCED))).isEqualTo(10);

        assertThat(team.enqueue(Trap.ALARM, 2, catalog, diamonds -> {
            assertThat(diamonds).isEqualTo(1);
            return OK;
        })).isEqualTo(OK);
        assertThat(team.enqueue(Trap.FATIGUE, 2, catalog, diamonds -> {
            assertThat(diamonds).isEqualTo(2);
            return OK;
        })).isEqualTo(OK);
        assertThat(team.enqueue(Trap.BLIND, 2, catalog, diamonds -> {
            throw new AssertionError("A full queue cannot charge for a trap");
        })).isEqualTo(QUEUE_FULL);
        assertThat(team.trigger(true)).isNull();
        assertThat(team.traps()).containsExactly(Trap.ALARM, Trap.FATIGUE);
        assertThat(team.trigger(false)).isEqualTo(Trap.ALARM);
        assertThat(team.trigger(false)).isEqualTo(Trap.FATIGUE);
    }

    @Test void generatorTiersAndForgeProductionUseMatchTime() {
        var settings = settings(Map.of());
        var diamond = new GeneratorClock(settings.diamond());
        assertThat(diamond.advance(599, 0)).isFalse();
        assertThat(diamond.advance(600, 0)).isTrue();
        assertThat(diamond.seconds(600)).isEqualTo(30);
        assertThat(diamond.advance(7200, 0)).isTrue();
        assertThat(diamond.tier()).isEqualTo(2);
        assertThat(diamond.seconds(7200)).isEqualTo(22);

        var emerald = new GeneratorClock(settings.forgeEmerald());
        assertThat(emerald.advance(900, 2)).isFalse();
        assertThat(emerald.advance(1000, 3)).isFalse();
        assertThat(emerald.advance(1799, 3)).isFalse();
        assertThat(emerald.advance(1800, 3)).isTrue();
        assertThat(emerald.advance(2000, 4)).isFalse();
        assertThat(emerald.seconds(2000)).isEqualTo(25);
    }

    @Test void allModesGetTheExpectedBasesAndWeeklyRotationUsesWholeWeeks() {
        var solo = settings(Map.of("game.mode", "solo"));
        var doubles = settings(Map.of("game.mode", "doubles"));
        var fours = settings(Map.of("teams.size", "4"));
        assertThat(solo.capacity()).isEqualTo(8);
        assertThat(doubles.capacity()).isEqualTo(16);
        assertThat(new ArenaPlan(doubles).bases).hasSize(8);
        assertThat(new ArenaPlan(fours).bases).hasSize(4);

        var source = new GameSettings(Map.of(), MatchDriver.yaml(getClass(), "config.yml"));
        LocalDate epoch = LocalDate.of(2026, 11, 30);
        assertThat(BedWarsSettings.select(source, epoch.minusDays(1)).id()).isEqualTo("crafter-forge");
        assertThat(BedWarsSettings.select(source, epoch.plusDays(6)).id()).isEqualTo("wind-rush");
        assertThat(BedWarsSettings.select(source, epoch.plusDays(7)).id()).isEqualTo("mace-mayhem");
        assertThat(BedWarsSettings.select(source, epoch.plusDays(14)).vaults().rewards())
            .contains(new BedWarsSettings.Reward(Material.DIAMOND, 3));
        assertThat(BedWarsSettings.select(source, epoch.plusDays(21)).forge()).isNotNull();
    }

    @Test void eggModesKeepTheirQueueNamesAndUseTheCorrespondingTeamLayouts() {
        for (var layout : java.util.List.of(BedWarsSettings.Mode.SOLO, BedWarsSettings.Mode.DOUBLES, BedWarsSettings.Mode.FOURS)) {
            String mode = "eggwars-" + layout.id;
            var rules = settings(Map.of("game.mode", mode, "teams.size", Integer.toString(layout.size)));
            assertThat(rules.mode().id).isEqualTo(mode);
            assertThat(rules.mode().teams).isEqualTo(layout.teams);
            assertThat(rules.mode().size).isEqualTo(layout.size);
            assertThat(rules.capacity()).isEqualTo(layout.teams * layout.size);
            assertThat(rules.diamond().tierAt()).isEmpty();
            assertThat(rules.emerald().tierAt()).isEmpty();
        }
        org.assertj.core.api.Assertions.assertThatIllegalArgumentException().isThrownBy(() ->
            settings(Map.of("game.mode", "eggwars-fours", "teams.size", "2")));
    }

    @Test void earnedRespawnSurvivesBedDestructionAndToolsDowngradeOneTier() {
        var life = new BedWarsLife();
        life.loadout.pickaxe = 3;
        life.loadout.axe = 1;
        life.loadout.armour = 3;
        assertThat(life.die(true, 200, 5)).isTrue();
        assertThat(life.seconds(200)).isEqualTo(5);
        assertThat(life.ready(299)).isFalse();
        assertThat(life.ready(300)).isTrue();
        life.respawn(300, 3);
        assertThat(life.protectedUntil).isEqualTo(360);
        assertThat(life.loadout.pickaxe).isEqualTo(2);
        assertThat(life.loadout.axe).isEqualTo(1);
        assertThat(life.loadout.armour).isEqualTo(3);
        assertThat(life.die(false, 400, 5)).isFalse();
    }

    private ShopCatalog catalog() { return new ShopCatalog(MatchDriver.yaml(getClass(), "shop.yml")); }

    private BedWarsSettings settings(Map<String, String> overrides) {
        return BedWarsSettings.load(new GameSettings(overrides, MatchDriver.yaml(getClass(), "config.yml")),
            16, LocalDate.of(2026, 12, 2));
    }
}
