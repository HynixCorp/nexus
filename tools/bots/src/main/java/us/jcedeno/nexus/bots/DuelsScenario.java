package us.jcedeno.nexus.bots;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/** Exercises two solo rooms and a party room through real clients on one backend. */
public final class DuelsScenario {
    private static final Pattern FIGHT = Pattern.compile("^Fight!");
    private static final Pattern WINNER = Pattern.compile("^Winner · (.+)$");
    private static final Pattern POSITION = Pattern.compile("pos=\\((-?[0-9]+\\.[0-9]),");

    private final List<Bot> players = new ArrayList<>();
    private final Set<Bot> switching = ConcurrentHashMap.newKeySet();

    /** Starts the eight headless clients on the supplied Velocity port. */
    public static void main(String[] args) throws Exception {
        new DuelsScenario().run(Integer.parseInt(args[0]));
    }

    private void run(int port) throws Exception {
        for (int i = 1; i <= 8; i++) players.add(new Bot("NexusBot%02d".formatted(i), "127.0.0.1", port));
        try (var ticks = Executors.newSingleThreadScheduledExecutor()) {
            ticks.scheduleWithFixedDelay(() -> players.stream().filter(bot -> !switching.contains(bot)).forEach(Bot::tick),
                50, 50, TimeUnit.MILLISECONDS);
            for (Bot player : players) {
                player.session.connect(false);
                Thread.sleep(150);
            }
            await(70, () -> players.stream().allMatch(bot -> bot.ready));
            enqueue("solo-one", 0, 1);
            enqueue("solo-two", 2, 3);
            enqueue("parties", 4, 5, 6, 7);
            System.out.println("PASS three fights started before any result");

            checkRoom(0, 1, 2, 4, "duel-isolation-solo");
            checkRoom(4, 5, 0, 2, "duel-isolation-party");
            // Progression's stock Duels rules require at least 15 seconds of gameplay for rating.
            long eligibleAt = System.nanoTime() + Duration.ofSeconds(16).toNanos();
            await(20, () -> System.nanoTime() >= eligibleAt);
            combat();
            verifyInventory();
            verifyRating();
        } finally {
            players.forEach(Bot::close);
        }
    }

    private void enqueue(String group, int... indexes) throws InterruptedException {
        // A headless client must not send play-state tick packets during Velocity's configuration phase.
        Arrays.stream(indexes).mapToObj(this::player).forEach(switching::add);
        System.out.println("E2E fixture enqueue " + group);
        System.out.flush();
        await(40, () -> Arrays.stream(indexes).allMatch(index -> received(index, 0, "title", FIGHT)));
        Arrays.stream(indexes).mapToObj(this::player).forEach(switching::remove);
        if (players.stream().anyMatch(player -> player.journal.find(0, "title", WINNER) != null))
            throw new IllegalStateException("A fight ended before the other rooms started");
    }

    private void checkRoom(int speaker, int teammate, int other, int third, String marker) throws InterruptedException {
        var pattern = Pattern.compile(marker);
        player(speaker).chat(marker);
        await(5, () -> received(teammate, 0, "chat", pattern));
        Thread.sleep(600);
        if (received(other, 0, "chat", pattern) || received(third, 0, "chat", pattern))
            throw new IllegalStateException("Chat crossed arena boundaries");
        System.out.println("PASS isolated chat " + marker);
    }

    private void combat() throws InterruptedException {
        // Separate the attacking teammates from their own nearest target by walking up their own lane.
        var first = player(4);
        var second = player(5);
        double firstDirection = travel(first);
        double secondDirection = travel(second);
        for (int i = 0; i < 51; i++) {
            first.move(firstDirection * .27, 0, 0, true);
            second.move(secondDirection * .27, 0, 0, true);
            player(0).attack(true);
            player(2).attack(true);
            Thread.sleep(65);
        }
        await(50, () -> {
            for (int i : new int[]{0, 2, 4, 5}) player(i).attack(true);
            return received(0, 0, "title", WINNER) && received(2, 0, "title", WINNER) && received(4, 0, "title", WINNER);
        });
        if (players.stream().mapToInt(player -> player.meleeHits).sum() == 0)
            throw new IllegalStateException("No real melee damage was received");
        for (int witness : new int[]{0, 2, 4}) {
            System.out.println("PASS " + player(witness).name + " saw " + player(witness).journal.find(0, "title", WINNER).text());
        }
    }

    private static double travel(Bot player) {
        var found = POSITION.matcher(player.combatEvidence());
        if (!found.find()) throw new IllegalStateException("No arena coordinate for " + player.name);
        double x = Double.parseDouble(found.group(1));
        double center = Math.floor(x / 384) * 384 + 16.5;
        return Math.signum(center - x);
    }

    private void verifyInventory() throws InterruptedException {
        player(0).command("duel inventory " + player(1).name);
        await(8, () -> received(0, 0, "menu", Pattern.compile("Inventory · " + player(1).name)));
        System.out.println("PASS final inventory opened by participant");
    }

    private void verifyRating() throws InterruptedException {
        var bot = player(0);
        bot.closeMenu();
        long mark = bot.journal.mark();
        var rating = Pattern.compile("Duels rating [0-9]+ · Placement");
        long[] nextRequest = {0};
        await(12, () -> {
            if (received(0, mark, "chat", rating)) return true;
            long now = System.nanoTime();
            if (now >= nextRequest[0]) {
                bot.command("duel rating");
                nextRequest[0] = now + Duration.ofSeconds(1).toNanos();
            }
            return false;
        });
        System.out.println("PASS ranked rating appears in game");
    }

    private Bot player(int index) { return players.get(index); }

    private boolean received(int index, long after, String channel, Pattern pattern) {
        return player(index).journal.find(after, channel, pattern) != null;
    }

    private void await(int seconds, BooleanSupplier predicate) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos();
        while (!predicate.getAsBoolean()) {
            if (players.stream().anyMatch(player -> player.disconnect != null) || System.nanoTime() >= deadline) {
                players.forEach(player -> System.out.println(player.combatEvidence() + " " + player.journal.recent()));
                throw new IllegalStateException("Duels clients disconnected or timed out after " + seconds + " seconds");
            }
            Thread.sleep(70);
        }
    }
}
