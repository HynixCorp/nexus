package us.jcedeno.nexus.buildbattle;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.GameSettings;
import us.jcedeno.nexus.testing.MatchDriver;

class GuessRoundTest {
    private final UUID builder = UUID.randomUUID();
    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();
    private final UUID third = UUID.randomUUID();

    @Test void revealsOneNewLetterAtEachIntervalAndNeverSpellsOutTheAnswer() {
        var round = round();
        assertThat(round.hint(0)).isEqualTo("____-___");
        assertThat(round.hint(11)).isEqualTo(round.hint(0));
        assertThat(round.hint(12).replaceAll("[^\\p{L}]", "")).hasSize(1);
        assertThat(round.hint(24).replaceAll("[^\\p{L}]", "")).hasSize(2);
        assertThat(round.hint(120)).hasSize(8).contains("_", "-");
    }

    @Test void awardsSpeedPointsOnceAndAcceptsAliasesCaseAndPunctuation() {
        var round = round();
        assertThat(round.guess(builder, "Snow fox", 0)).isZero();
        assertThat(round.guess(UUID.randomUUID(), "Snow fox", 0)).isZero();
        assertThat(round.guess(first, "fox", 0)).isZero();
        assertThat(round.guess(first, "SNÖW FOX!", 0)).isEqualTo(12);
        assertThat(round.guess(first, "Snow-Fox", 5)).isZero();
        assertThat(round.guess(second, "Arctic Fox", 30)).isEqualTo(7);
        assertThat(round.guess(third, "Snow-Fox", 60)).isZero();
        assertThat(round.complete()).isFalse();
        assertThat(round.guess(third, "Snow-Fox", 59)).isEqualTo(3);
        assertThat(round.correctCount()).isEqualTo(3);
        assertThat(round.complete()).isTrue();
    }

    private GuessRound round() {
        var settings = BuildSettings.load(new GameSettings(Map.of("game.mode", "guess-the-build"),
            MatchDriver.yaml(getClass(), "config.yml")), 16);
        var theme = new ThemeDeck.Theme("Snow-Fox", "animals", ThemeDeck.Difficulty.NORMAL, 1, Set.of("Arctic Fox"));
        return new GuessRound(builder, Set.of(builder, first, second, third), theme, settings, new SplittableRandom(19));
    }
}
