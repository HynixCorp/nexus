package us.jcedeno.nexus.buildbattle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.random.RandomGenerator;

/** Keeps a round's answer private, reveals letter positions, and scores each eligible guess once. */
final class GuessRound {
    private final UUID builder;
    private final ThemeDeck.Theme theme;
    private final int seconds;
    private final int interval;
    private final int maximum;
    private final int minimum;
    private final Set<UUID> correct = new HashSet<>();
    private final Set<UUID> guessers;
    private final int[] letters;
    private final List<Integer> revealOrder = new ArrayList<>();

    GuessRound(UUID builder, Set<UUID> guessers, ThemeDeck.Theme theme, BuildSettings settings, RandomGenerator random) {
        this.builder = builder;
        this.theme = theme;
        this.guessers = new HashSet<>(guessers);
        this.guessers.remove(builder);
        seconds = settings.guessTime();
        interval = settings.hintInterval();
        maximum = settings.guessPoints();
        minimum = settings.minimumGuessPoints();
        letters = theme.name().codePoints().toArray();
        for (int index = 0; index < letters.length; index++) {
            if (Character.isLetterOrDigit(letters[index])) revealOrder.add(index);
        }
        Collections.shuffle(revealOrder, random);
    }

    UUID builder() { return builder; }
    ThemeDeck.Theme theme() { return theme; }
    int correctCount() { return correct.size(); }

    boolean canGuess(UUID player) { return guessers.contains(player) && !correct.contains(player); }

    int guess(UUID player, String text, long elapsed) {
        if (elapsed >= seconds || !canGuess(player) || !theme.matches(text)) return 0;
        correct.add(player);
        long remaining = seconds - Math.max(0, elapsed);
        return minimum + (int) ((maximum - minimum) * remaining / seconds);
    }

    boolean complete() { return correct.containsAll(guessers); }

    String hint(long elapsed) {
        int count = Math.clamp(elapsed / interval, 0, revealOrder.size() - 1);
        var visible = new HashSet<>(revealOrder.subList(0, count));
        var hint = new StringBuilder();
        for (int index = 0; index < letters.length; index++) {
            if (Character.isLetterOrDigit(letters[index]) && !visible.contains(index)) hint.append('_');
            else hint.appendCodePoint(letters[index]);
        }
        return hint.toString();
    }
}
