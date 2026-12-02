package us.jcedeno.nexus.kitpvp;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Map;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.core.status.SessionReporterProbe;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.proto.v1.SessionResult;
import us.jcedeno.nexus.testing.PaperExtension;

class KitPvPTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private KitRules rules;
    private Combat combat;
    private final Arena.Room room = new Arena.Room("main", 0, 36);

    @BeforeEach
    void load() throws Exception {
        try (var input = new InputStreamReader(getClass().getResourceAsStream("/config.yml"), StandardCharsets.UTF_8)) {
            var config = YamlConfiguration.loadConfiguration(input);
            rules = KitRules.load(config, new GameSettings(Map.of(), config));
        }
        combat = new Combat(rules);
    }

    @Test
    void cooldownSurvivesARespawnAndReconnectAndDoesNotPromoteTheAssist() {
        var first = fighter("First");
        var last = fighter("Last");
        var target = fighter("Target");
        combat.hit(first, target, 20);
        combat.hit(last, target, 28);
        var death = combat.death(target, 30);
        assertThat(death.killer()).isSameAs(last);
        assertThat(death.assists()).containsExactly(first);
        assertThat(death.rewarded()).isTrue();

        target = new Combat.Fighter(target.player, room, rules.defaultKit());
        combat.begin(target);
        combat.hit(first, target, 80);
        combat.hit(last, target, 90);
        var repeat = combat.death(target, 100);
        assertThat(repeat.killer()).isSameAs(last);
        assertThat(repeat.assists()).isEmpty();
        assertThat(repeat.rewarded()).isFalse();
        assertThat(last.streak).isEqualTo(1);
        assertThat(first.streak).isZero();

        long expired = 20L * rules.opponentSeconds() + 31;
        combat.prune(expired);
        combat.begin(target);
        combat.hit(last, target, expired);
        assertThat(combat.death(target, expired + 1).rewarded()).isTrue();
        assertThat(last.streak).isEqualTo(2);
    }

    @Test
    void streakGivesEscalatingItemsAndAClaimableBounty() {
        var leader = fighter("Leader");
        for (int i = 1; i <= 10; i++) {
            var opponent = fighter("Opponent" + i);
            combat.hit(leader, opponent, i * 10);
            assertThat(combat.death(opponent, i * 10 + 1).rewarded()).isTrue();
            assertThat(rules.streaks().bounty(leader.streak)).isEqualTo(i >= 5);
        }
        assertThat(rules.streaks().reward(3).getFirst().material()).isEqualTo(Material.GOLDEN_APPLE);
        assertThat(rules.streaks().reward(5).getFirst().material()).isEqualTo(Material.WIND_CHARGE);
        assertThat(rules.streaks().reward(10).getFirst().material()).isEqualTo(Material.MACE);
        assertThat(rules.streaks().reward(4)).isEmpty();
        var hunter = fighter("Hunter");
        combat.hit(hunter, leader, 120);
        assertThat(combat.death(leader, 121).bountyClaimed()).isTrue();
        assertThat(rules.streaks().bountyItems()).isNotEmpty();
        assertThat(leader.streak).isZero();
        assertThat(leader.best).isEqualTo(10);
    }

    @Test
    void combatLogoutIsADeathAndAnExpiredOrPreviousLifeHitCannotClaimCredit() {
        var attacker = fighter("Attacker");
        var victim = fighter("Victim");
        combat.hit(attacker, victim, 5);
        assertThat(combat.logout(victim, 9).killer()).isSameAs(attacker);
        assertThat(victim.deaths).isEqualTo(1);
        assertThat(victim.life).isNull();
        combat.begin(victim);
        assertThat(combat.logout(victim, 10)).isNull();
        assertThat(victim.deaths).isEqualTo(1);

        combat.begin(victim);
        combat.hit(attacker, victim, 20);
        combat.begin(attacker);
        assertThat(combat.death(victim, 21).killer()).isNull();

        combat.begin(victim);
        combat.hit(attacker, victim, 100);
        long expired = 101 + 20L * rules.combatSeconds();
        assertThat(combat.logout(victim, expired)).isNull();
        assertThat(victim.deaths).isEqualTo(2);
    }

    @Test
    void onlyAnActiveLifePastSpawnProtectionCanFight() {
        var player = fighter("Protected");
        assertThat(player.ready(999)).isFalse();
        player.dropped = true;
        player.protectedUntil = 100;
        assertThat(player.ready(99)).isFalse();
        assertThat(player.ready(100)).isTrue();
        player.moving = true;
        assertThat(player.ready(100)).isFalse();
        combat.end(player);
        assertThat(player.ready(101)).isFalse();
    }

    @Test
    void appearanceAndMasteryDependOnlyOnEarnedKitKillsAndLayoutsArePermutations() {
        var classic = rules.kits().get("classic");
        assertThat(classic.kit().items().get(0).material()).isEqualTo(Material.IRON_SWORD);
        assertThat(classic.hasAppearance(24)).isFalse();
        assertThat(classic.hasAppearance(25)).isTrue();
        assertThat(classic.level(0)).isEqualTo(1);
        assertThat(classic.level(10)).isEqualTo(2);
        assertThat(classic.level(150)).isEqualTo(4);
        assertThat(KitLayouts.valid("801234567")).isTrue();
        assertThat(KitLayouts.valid("012345677")).isFalse();
        assertThat(KitLayouts.valid("01234567!")).isFalse();
    }

    @Test
    void submitsOneWindowWithCreditedPlayersAndCountersThroughSessionReporter() {
        var out = new ArrayList<SessionResult>();
        var clock = new MutableClock();
        var attacker = fighter("Killer");
        var target = fighter("Target");
        var other = fighter("Other");
        paper.enable(plugin -> {
            var reporter = SessionReporterProbe.start(plugin, clock, out);
            var stats = new CombatStats(clock, reporter::add);
            var kit = rules.kits().get(attacker.kit);
            combat.hit(other, target, 1);
            combat.hit(attacker, target, 2);
            stats.record(combat.death(target, 3), kit, false);
            combat.begin(target);
            combat.hit(attacker, target, 5);
            stats.record(combat.death(target, 6), kit, false);
            combat.hit(attacker, other, 7);
            stats.record(combat.death(other, 8), kit, true);
        });
        clock.at = Instant.ofEpochSecond(64);
        paper.server().getScheduler().performTicks(20);
        assertThat(out).isEmpty();
        clock.at = Instant.ofEpochSecond(65);
        paper.server().getScheduler().performTicks(40);
        assertThat(out).hasSize(1);
        var result = out.getFirst();
        assertThat(result.getWindowStart().getSeconds()).isZero();
        assertThat(result.getStatsOrThrow(attacker.id().toString()).getDeltasMap())
            .containsExactlyInAnyOrderEntriesOf(Map.of("games_played", 1L, "kills", 2L,
                "kit_classic_kills", 2L, "streak_milestones", 1L));
        assertThat(result.getStatsOrThrow(target.id().toString()).getDeltasMap())
            .containsExactlyInAnyOrderEntriesOf(Map.of("games_played", 1L, "deaths", 1L));
        assertThat(result.getStatsOrThrow(other.id().toString()).getDeltasMap())
            .containsExactlyInAnyOrderEntriesOf(Map.of("games_played", 1L, "assists", 1L, "deaths", 1L));
    }

    private Combat.Fighter fighter(String name) {
        var fighter = new Combat.Fighter(paper.server().addPlayer(name), room, rules.defaultKit());
        combat.begin(fighter);
        return fighter;
    }

    private static final class MutableClock extends Clock {
        Instant at = Instant.ofEpochSecond(10);

        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(at, zone); }
        @Override public Instant instant() { return at; }
    }
}
