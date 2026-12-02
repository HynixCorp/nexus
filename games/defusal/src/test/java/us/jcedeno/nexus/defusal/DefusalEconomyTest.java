package us.jcedeno.nexus.defusal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.testing.MatchDriver;

class DefusalEconomyTest {
    @Test void spendingLossStreaksAndCapsAreAppliedOncePerRound() {
        var config = MatchDriver.yaml(DefusalEconomyTest.class, "config.yml");
        var rules = DefusalRules.load(config, Map.of("defusal.economy.loss-bonus-cap", "1700",
            "defusal.economy.maximum", "7000"), 10, false);
        UUID ember = UUID.randomUUID();
        UUID tide = UUID.randomUUID();
        var score = new DefusalScore(rules, Map.of(ember, DefusalTeam.EMBER, tide, DefusalTeam.TIDE));
        assertThat(score.spend(ember, 801)).isFalse();
        assertThat(score.spend(ember, 800)).isTrue();
        assertThat(score.spend(ember, 1)).isFalse();

        score.credit(ember, rules.economy().kill() + rules.economy().plant());
        score.finishRound(DefusalTeam.TIDE);
        assertThat(score.balance(ember)).isEqualTo(2000);
        assertThat(score.balance(tide)).isEqualTo(3800);
        score.finishRound(DefusalTeam.TIDE);
        assertThat(score.balance(ember)).isEqualTo(3700);
        score.finishRound(DefusalTeam.TIDE);
        assertThat(score.balance(ember)).isEqualTo(5400);
        assertThat(score.balance(tide)).isEqualTo(7000);
        score.finishRound(DefusalTeam.EMBER);
        assertThat(score.spend(ember, 7000)).isTrue();
        score.finishRound(DefusalTeam.TIDE);
        assertThat(score.balance(ember)).isEqualTo(1400);
    }

    @Test void equippedWeaponCannotFireUntilReloadAndCadenceHaveElapsed() {
        var config = MatchDriver.yaml(DefusalEconomyTest.class, "config.yml");
        var weapon = DefusalRules.load(config, Map.of("defusal.weapons.rivet.magazine", "1"), 10, false)
            .weapons().get("rivet");
        var loadout = new DefusalLoadout(weapon);
        assertThat(loadout.fire(weapon, 20)).isTrue();
        assertThat(loadout.fire(weapon, 21)).isFalse();
        assertThat(loadout.reload(weapon, 21)).isTrue();
        assertThat(loadout.reload(weapon, 22)).isFalse();
        loadout.tick(weapon, 21 + weapon.reload() - 1);
        assertThat(loadout.fire(weapon, 21 + weapon.reload() - 1)).isFalse();
        loadout.tick(weapon, 21 + weapon.reload());
        assertThat(loadout.fire(weapon, 21 + weapon.reload())).isTrue();
        assertThat(loadout.ammo()).isZero();
    }
}
