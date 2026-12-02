package us.jcedeno.nexus.buildbattle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.buildbattle.BuildSettings.Mode;
import us.jcedeno.nexus.buildbattle.ThemeDeck.Difficulty;
import us.jcedeno.nexus.buildbattle.ThemeDeck.Theme;
import us.jcedeno.nexus.testing.MatchDriver;

class ThemeDeckTest {
    private static final Theme LIGHT = new Theme("Lighthouse", "buildings", Difficulty.NORMAL, 3, Set.of());
    private static final Theme FOX = new Theme("Fox", "animals", Difficulty.EASY, 1, Set.of());
    private static final Theme KITE = new Theme("Kite", "objects", Difficulty.EASY, 1, Set.of());
    private static final Theme MARKET = new Theme("Midnight Market", "buildings", Difficulty.HARD, 2, Set.of());

    @Test void filtersDifficultyAndDrawsDistinctThemesWithTheirConfiguredWeights() {
        var deck = new ThemeDeck(List.of(LIGHT, FOX, KITE, MARKET), 2, List.of());
        var random = mock(RandomGenerator.class);
        when(random.nextLong(5)).thenReturn(2L);
        when(random.nextLong(2)).thenReturn(0L);
        assertThat(deck.choices(Mode.SOLO, false, 3, random)).containsExactly(LIGHT, FOX, KITE);
        assertThat(deck.choices(Mode.PRO, false, 1, new SplittableRandom(2))).containsExactly(MARKET);
        assertThat(deck.choices(Mode.GUESS, false, 4, new SplittableRandom(4))).containsExactlyInAnyOrder(LIGHT, FOX, KITE, MARKET);
    }

    @Test void releasesOldestBlacklistedThemeWhenDeckDoesNotHaveEnoughChoices() {
        var deck = new ThemeDeck(List.of(LIGHT, FOX, KITE, MARKET), 2, List.of());
        deck.played(LIGHT);
        assertThat(deck.played(FOX)).containsExactly("fox", "lighthouse");
        assertThat(deck.choices(Mode.GUESS, false, 3, new SplittableRandom(9)))
            .containsExactlyInAnyOrder(KITE, MARKET, LIGHT);
        assertThat(deck.played(KITE)).containsExactly("kite", "fox");
    }

    @Test void replacesEarlierVotesAndGivesEveryThemeOneBaseTicket() {
        var ballot = new ThemeDeck.Ballot(List.of(LIGHT, FOX, KITE));
        var builder = UUID.randomUUID();
        assertThat(ballot.vote(builder, 0)).isTrue();
        assertThat(ballot.vote(builder, 2)).isTrue();
        assertThat(ballot.vote(UUID.randomUUID(), 1)).isTrue();
        assertThat(ballot.vote(builder, 3)).isFalse();

        // Ticket ranges are [0], [1..5], and [6..10].
        var random = mock(RandomGenerator.class);
        when(random.nextLong(11)).thenReturn(0L, 1L, 5L, 6L, 10L);
        assertThat(List.of(ballot.choose(4, random), ballot.choose(4, random), ballot.choose(4, random),
            ballot.choose(4, random), ballot.choose(4, random))).containsExactly(LIGHT, FOX, FOX, KITE, KITE);
    }

    @Test void packagedDeckHasEnoughThemesForEveryModeAndCustomNamesAreValidated() {
        var deck = new ThemeDeck(ThemeDeck.load(MatchDriver.yaml(getClass(), "themes.yml")), 6, List.of());
        for (var mode : Mode.values()) {
            assertThat(deck.choices(mode, false, 3, new SplittableRandom(12))).hasSize(3);
        }
        var custom = new ThemeDeck(ThemeDeck.custom("Paper Lantern | Snow Fox | Garden"), 6, List.of());
        assertThat(custom.choices(Mode.PRO, true, 3, new SplittableRandom(13))).hasSize(3);
        assertThatIllegalArgumentException().isThrownBy(() ->
            new ThemeDeck(ThemeDeck.custom("Snow-Fox | snow fox | Garden"), 6, List.of()));
        assertThatIllegalArgumentException().isThrownBy(() -> ThemeDeck.custom("Fox | | Garden"));
    }
}
