package us.jcedeno.nexus.murdermystery;

import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.UUID;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import us.jcedeno.nexus.murdermystery.RoleDraft.Role;
import us.jcedeno.nexus.murdermystery.Round.Bow;
import us.jcedeno.nexus.murdermystery.Round.LossType;
import us.jcedeno.nexus.murdermystery.Round.Victory;
import us.jcedeno.nexus.murdermystery.Round.Weapon;
import static org.assertj.core.api.Assertions.assertThat;

class RoundTest {
    private static final List<UUID> PLAYERS = IntStream.range(1, 7).mapToObj(i -> new UUID(0, i)).toList();
    private static final UUID A = PLAYERS.get(0);
    private static final UUID B = PLAYERS.get(1);
    private static final UUID C = PLAYERS.get(2);
    private static final UUID D = PLAYERS.get(3);

    @ParameterizedTest
    @EnumSource(Mode.class)
    void assignsExactlyOneRoleToEachEntrant(Mode mode) {
        var draft = new RoleDraft(new Random(42));
        var roles = draft.deal(mode, PLAYERS);

        assertThat(roles.keySet()).containsExactlyInAnyOrderElementsOf(PLAYERS);
        switch (mode) {
            case CLASSIC -> assertThat(roles.values()).containsExactlyInAnyOrder(
                Role.MURDERER, Role.DETECTIVE, Role.INNOCENT, Role.INNOCENT, Role.INNOCENT, Role.INNOCENT);
            case DOUBLE_UP -> assertThat(roles.values()).containsExactlyInAnyOrder(
                Role.MURDERER, Role.MURDERER, Role.DETECTIVE, Role.DETECTIVE, Role.INNOCENT, Role.INNOCENT);
            case INFECTION -> assertThat(roles.values()).containsExactlyInAnyOrder(
                Role.INFECTED, Role.SURVIVOR, Role.SURVIVOR, Role.SURVIVOR, Role.SURVIVOR, Role.SURVIVOR);
            case ASSASSINS -> assertThat(roles.values()).containsOnly(Role.ASSASSIN);
        }
    }

    @Test
    void tracksRoleChancesWithinTheDraftOnly() {
        var draft = new RoleDraft(new Random(2));
        var roles = draft.deal(Mode.CLASSIC, PLAYERS);
        roles.forEach((id, role) -> assertThat(draft.weight(Role.MURDERER, id))
            .isEqualTo(role == Role.MURDERER ? 1 : 2));
        assertThat(new RoleDraft(new Random(2)).weight(Role.MURDERER, A)).isOne();
    }

    @Test
    void classicAwardsTheLivingSideIncludingEligibleTeammates() {
        var round = classic();
        round.hit(A, B, Weapon.KNIFE);
        assertThat(round.outcome(1, 100, 0)).isNull();
        round.hit(C, A, Weapon.BOW);
        assertThat(round.outcome(2, 100, 0)).satisfies(result -> {
            assertThat(result.victory()).isEqualTo(Victory.LAW);
            assertThat(result.winners()).containsExactlyInAnyOrder(B, C);
        });
        assertThat(classic().outcome(100, 100, 0).victory()).isEqualTo(Victory.LAW);
    }

    @Test
    void classicLastMurdererWinsAfterBothLawPlayersAreEliminated() {
        var round = classic();
        round.hit(A, B, Weapon.KNIFE);
        round.hit(A, C, Weapon.KNIFE);
        assertThat(round.outcome(2, 100, 0)).isEqualTo(new Round.Result(Victory.MURDERERS, List.of(A)));
    }

    @Test
    void doubleUpRequiresBothMurderersToFallAndBothBowsCanDrop() {
        var round = new Round(Mode.DOUBLE_UP, Map.of(A, Role.MURDERER, B, Role.MURDERER, C, Role.DETECTIVE,
            D, Role.DETECTIVE, PLAYERS.get(4), Role.INNOCENT), new Random(1));
        UUID innocent = PLAYERS.get(4);
        assertThat(round.hit(A, C, Weapon.KNIFE).losses()).singleElement().satisfies(loss -> assertThat(loss.dropBow()).isTrue());
        assertThat(round.hit(A, D, Weapon.KNIFE).losses()).singleElement().satisfies(loss -> assertThat(loss.dropBow()).isTrue());
        assertThat(round.claimDetectiveBow(A)).isFalse();
        assertThat(round.claimDetectiveBow(innocent)).isTrue();
        assertThat(round.claimDetectiveBow(innocent)).isFalse();
        assertThat(round.bow(innocent)).isEqualTo(Bow.DETECTIVE);
        round.hit(innocent, A, Weapon.BOW);
        assertThat(round.outcome(3, 100, 0)).isNull();
        round.hit(innocent, B, Weapon.BOW);
        assertThat(round.outcome(4, 100, 0).victory()).isEqualTo(Victory.LAW);
    }

    @Test
    void goldBuysOneShotAndFriendlyFireEliminatesBothPlayersWithoutACreditedKill() {
        var round = classic();
        assertThat(round.takeGold(A, 2)).isFalse();
        assertThat(round.takeGold(C, 2)).isTrue();
        assertThat(round.bow(C)).isEqualTo(Bow.NONE);
        assertThat(round.takeGold(C, 2)).isTrue();
        assertThat(round.bow(C)).isEqualTo(Bow.GOLD);
        round.spentGoldBow(C, 2);
        assertThat(round.bow(C)).isEqualTo(Bow.NONE);
        var strike = round.hit(C, B, Weapon.BOW);
        assertThat(strike.penalty()).isTrue();
        assertThat(strike.killer()).isNull();
        assertThat(strike.losses()).extracting(Round.Loss::player).containsExactly(B, C);
        assertThat(round.outcome(2, 100, 0).victory()).isEqualTo(Victory.MURDERERS);
    }

    @Test
    void infectionRespawnsInfectedAndGivesTheLastSurvivorADeadline() {
        var round = infection();
        assertThat(round.hit(B, A, Weapon.BOW).losses()).singleElement()
            .extracting(Round.Loss::type).isEqualTo(LossType.RESPAWNED);
        assertThat(round.alive(A)).isTrue();
        assertThat(round.hit(A, B, Weapon.KNIFE).losses()).singleElement()
            .extracting(Round.Loss::type).isEqualTo(LossType.CONVERTED);
        assertThat(round.role(B)).isEqualTo(Role.INFECTED);
        assertThat(round.bow(B)).isEqualTo(Bow.NONE);
        assertThat(round.outcome(4, 100, 10)).isNull();
        assertThat(round.survivorDeadline(10)).isEqualTo(14);
        assertThat(round.outcome(14, 100, 10)).isEqualTo(new Round.Result(Victory.SURVIVORS, List.of(C)));
    }

    @Test
    void infectionAwardsAllCurrentInfectedOnFullConversionAndSurvivorsAtTimeout() {
        var round = infection();
        round.hit(A, B, Weapon.KNIFE);
        round.hit(B, C, Weapon.KNIFE);
        assertThat(round.outcome(5, 100, 10)).satisfies(result -> {
            assertThat(result.victory()).isEqualTo(Victory.INFECTED);
            assertThat(result.winners()).containsExactlyInAnyOrder(A, B, C);
        });
        assertThat(infection().outcome(100, 100, 10).victory()).isEqualTo(Victory.SURVIVORS);
    }

    @Test
    void assassinsRotateOnlyTheBrokenLinksAndCanDefendAgainstTheirHunter() {
        var round = new Round(Mode.ASSASSINS, Map.of(A, Role.ASSASSIN, B, Role.ASSASSIN, C, Role.ASSASSIN,
            D, Role.ASSASSIN), new Random(17));
        UUID target = round.target(A);
        UUID hunter = round.hunter(A);
        UUID next = round.target(target);
        assertThat(round.hit(A, next, Weapon.KNIFE)).isEqualTo(Round.Strike.MISS);
        assertThat(round.hit(A, target, Weapon.KNIFE).killer()).isEqualTo(A);
        assertThat(round.target(A)).isEqualTo(next);
        assertThat(round.hunter(next)).isEqualTo(A);
        assertThat(round.hunter(A)).isEqualTo(hunter);
        assertThat(round.hit(A, hunter, Weapon.KNIFE).killer()).isEqualTo(A);
        assertThat(round.target(A)).isEqualTo(next);
        assertThat(round.target(next)).isEqualTo(A);
        assertThat(round.outcome(100, 100, 0).victory()).isEqualTo(Victory.DRAW);
        round.hit(A, next, Weapon.KNIFE);
        assertThat(round.target(A)).isNull();
        assertThat(round.outcome(101, 120, 0)).isEqualTo(new Round.Result(Victory.ASSASSIN, List.of(A)));
    }

    private Round classic() {
        return new Round(Mode.CLASSIC, Map.of(A, Role.MURDERER, B, Role.DETECTIVE, C, Role.INNOCENT), new Random(1));
    }

    private Round infection() {
        return new Round(Mode.INFECTION, Map.of(A, Role.INFECTED, B, Role.SURVIVOR, C, Role.SURVIVOR), new Random(1));
    }
}
