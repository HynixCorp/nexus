package us.jcedeno.nexus.bots;

import com.google.gson.GsonBuilder;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.cloudburstmc.math.vector.Vector3i;
import org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction;
import org.geysermc.mcprotocollib.protocol.codec.MinecraftCodec;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PlayerAction;

/** Command-line entry point for the Nexus headless multiplayer scenarios. */
public final class Main {
    private Main() {}
    record Step(String action, String status, long millis, String evidence) {}
    record Report(String scenario, int protocol, int bots, String status, List<Step> tests) {}

    /** Runs one scenario and returns exit status 1 on the first failed step. */
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("swarm")) {
            Swarm.run(args);
            return;
        }
        if (args.length < 2 || !args[0].equals("scenario") || !args[1].matches("[a-z0-9_-]+") || args.length % 2 != 0)
            throw new IllegalArgumentException("scenario NAME [--host HOST] [--port PORT] [--bots N] [--report PATH] [--script PATH]");
        var options = new HashMap<String, String>();
        for (int i = 2; i < args.length; i += 2) {
            if (!Set.of("--host", "--port", "--bots", "--report", "--script").contains(args[i]))
                throw new IllegalArgumentException("Unknown option " + args[i]);
            options.put(args[i], args[i + 1]);
        }
        String name = args[1];
        int count = Integer.parseInt(options.getOrDefault("--bots", "2"));
        if (count < 1 || count > 12) throw new IllegalArgumentException("Expected 1 to 12 bots");
        List<String> script;
        if (options.containsKey("--script")) script = Files.readAllLines(Path.of(options.get("--script")));
        else try (var input = Main.class.getResourceAsStream("/scenarios/" + name + ".scenario")) {
            if (input == null) throw new IllegalArgumentException("Unknown scenario " + name);
            script = new BufferedReader(new InputStreamReader(input, StandardCharsets.UTF_8)).lines().toList();
        }
        var runner = new Runner(count, options.getOrDefault("--host", "127.0.0.1"),
            Integer.parseInt(options.getOrDefault("--port", "25565")));
        List<Step> steps = new ArrayList<>();
        boolean passed = true;
        try (var ticks = Executors.newSingleThreadScheduledExecutor()) {
            ticks.scheduleWithFixedDelay(() -> runner.bots.forEach(Bot::tick), 50, 50, TimeUnit.MILLISECONDS);
            for (String line : script) {
                line = line.strip();
                if (line.isEmpty() || line.startsWith("#")) continue;
                long start = System.nanoTime();
                String evidence;
                try {
                    evidence = runner.execute(line);
                } catch (Exception failure) {
                    passed = false;
                    evidence = failure.toString() + " Recent packets: " + runner.bots.get(runner.actor).journal.recent();
                    if (line.startsWith("fight"))
                        evidence += " Combat: " + String.join("; ", runner.bots.stream().map(Bot::combatEvidence).toList());
                }
                var result = new Step(line, passed ? "PASS" : "FAIL", (System.nanoTime() - start) / 1_000_000, evidence);
                steps.add(result);
                System.out.printf("%s %s (%d ms) %s%n", result.status, line, result.millis, evidence);
                if (!passed) break;
            }
        } finally {
            runner.bots.forEach(Bot::close);
        }
        var report = new Report(name, MinecraftCodec.CODEC.getProtocolVersion(), count, passed ? "PASS" : "FAIL", steps);
        Path out = Path.of(options.getOrDefault("--report", "build/reports/e2e/" + name + ".json")).toAbsolutePath();
        Files.createDirectories(out.getParent());
        Files.writeString(out, new GsonBuilder().setPrettyPrinting().create().toJson(report));
        System.out.println(report.status + " " + name + " · protocol " + report.protocol + " · " + out);
        if (!passed) System.exit(1);
    }

    private static final class Runner {
        final List<Bot> bots = new java.util.concurrent.CopyOnWriteArrayList<>();
        int actor;
        final Map<Bot, Long> cursors = new HashMap<>();
        static final long CLICK_SPACING_NANOS = TimeUnit.MILLISECONDS.toNanos(300);
        final Map<String, Long> lastClick = new HashMap<>();
        final Set<String> offline = new HashSet<>();
        final String host;
        final int port;
        long cursor;
        Integer spectatorFightStartHits;
        Runner(int count, String host, int port) {
            this.host = host;
            this.port = port;
            for (int i = 1; i <= count; i++) bots.add(new Bot("NexusBot%02d".formatted(i), host, port));
        }

        /** Fails when a client disconnected unexpectedly. Clients whose removal a step asserted are exempt until they rejoin. */
        void connected() {
            for (Bot b : bots)
                if (b.disconnect != null && !offline.contains(b.name))
                    throw new IllegalStateException(b.name + " disconnected: " + b.disconnect);
        }

        void await(int seconds, BooleanSupplier condition, boolean requireConnection) throws InterruptedException {
            long deadline = System.nanoTime() + seconds * 1_000_000_000L;
            while (!condition.getAsBoolean()) {
                if (requireConnection) connected();
                if (System.nanoTime() >= deadline) throw new IllegalStateException("Timed out after " + seconds + " s");
                Thread.sleep(50);
            }
        }

        int meleeHits() {
            return bots.stream().mapToInt(b -> b.meleeHits).sum();
        }

        String execute(String line) throws Exception {
            Bot witness = bots.get(actor);
            cursor = cursors.getOrDefault(witness, 0L);
            var words = line.split(" +", 2);
            String arg = words.length > 1 ? words[1] : "";
            switch (words[0]) {
                case "join" -> {
                    boolean ordered = arg.equals("ordered");
                    int spacing = arg.isEmpty() || ordered ? 0 : Integer.parseInt(arg);
                    if (spacing < 0 || spacing > 10_000) throw new IllegalArgumentException("Join spacing must be 0–10000 ms");
                    for (var bot : bots) {
                        if (bot != witness && spacing > 0) Thread.sleep(spacing);
                        bot.session.connect(false);
                        if (ordered) await(45, () -> bot.ready, true);
                    }
                    await(45, () -> bots.stream().allMatch(b -> b.ready), true);
                    return bots.size() + " acknowledged spawns";
                }
                case "actor" -> {
                    actor = Integer.parseInt(arg) - 1;
                    return bots.get(actor).name;
                }
                case "leave" -> {
                    witness.close();
                    await(10, () -> witness.disconnect != null, false);
                    offline.add(witness.name);
                    return witness.name + " disconnected";
                }
                case "rejoin", "reject" -> {
                    if (witness.disconnect == null) throw new IllegalStateException("Expected disconnected client");
                    Thread.sleep(3500);
                    var replacement = new Bot(witness.name, host, port);
                    bots.set(actor, replacement);
                    offline.add(witness.name);
                    replacement.session.connect(false);
                    if (words[0].equals("rejoin")) {
                        await(30, () -> replacement.ready || replacement.disconnect != null, false);
                        if (!replacement.ready) throw new IllegalStateException("Rejoin refused: " + replacement.disconnect);
                        offline.remove(witness.name);
                    }
                    else {
                        await(20, () -> replacement.disconnect != null, false);
                        if (replacement.ready || !Pattern.compile(arg, Pattern.CASE_INSENSITIVE)
                            .matcher(replacement.disconnect).find())
                            throw new IllegalStateException("Unexpected login result: " + replacement.disconnect);
                        return replacement.disconnect;
                    }
                    return replacement.name + " rejoined";
                }
                case "body-reconnect" -> {
                    Bot other = bots.get(Integer.parseInt(arg) - 1);
                    long mark = witness.journal.mark();
                    other.close();
                    var anyBody = Pattern.compile(".+");
                    await(15, () -> witness.journal.find(mark, "body-added", anyBody) != null, false);
                    var body = witness.journal.find(mark, "body-added", anyBody);
                    var replacement = new Bot(other.name, host, port);
                    bots.set(bots.indexOf(other), replacement);
                    replacement.session.connect(false);
                    await(30, () -> replacement.ready && witness.journal.find(body.index(), "body-removed",
                        Pattern.compile(Pattern.quote(body.text()))) != null, true);
                    return replacement.name + " rejoined, combat body " + body.text() + " removed";
                }
                case "fight-to-spectator" -> {
                    if (bots.size() < 3) throw new IllegalStateException("Needs three players");
                    spectatorFightStartHits = meleeHits();
                    long[] lastSummary = {System.nanoTime()};
                    await(Integer.parseInt(arg), () -> {
                        if (bots.stream().anyMatch(Bot::spectator)) return true;
                        bots.forEach(b -> b.attack(true));
                        if (System.nanoTime() - lastSummary[0] >= TimeUnit.SECONDS.toNanos(10)) {
                            bots.forEach(b -> System.out.println(b.combatEvidence()));
                            lastSummary[0] = System.nanoTime();
                        }
                        return false;
                    }, true);
                    actor = bots.indexOf(bots.stream().filter(Bot::spectator).findFirst().orElseThrow());
                    cursors.put(bots.get(actor), bots.get(actor).journal.mark());
                    return bots.get(actor).name + " entered spectator mode";
                }
                case "mark" -> cursors.put(witness, witness.journal.mark());
                case "fixture" -> {
                    // The local fixture watches the client log and performs the named setup step out of band,
                    // such as a control-plane call. The scenario then waits for its in-world effect.
                    if (arg.isBlank()) throw new IllegalArgumentException("fixture needs a request");
                    System.out.println("E2E fixture " + arg);
                    System.out.flush();
                    return "Requested fixture step: " + arg;
                }
                case "slot" -> {
                    var parts = arg.split(" +", 2);
                    await(12, () -> witness.slotMatches(Integer.parseInt(parts[0]), parts[1]), true);
                    return "Slot " + arg;
                }
                case "submit" -> witness.submit(Map.of("value", arg));
                case "populate-browser" -> {
                    // A page holds 28 rows. Create real public directory records via the standalone lobby UI.
                    for (int i = 1; i <= 28; i++) {
                        execute("mark");
                        execute("use 3");
                        execute("wait 12 menu Server templates");
                        execute("slot 23 SkyWars");
                        execute("click 23");
                        execute("wait 12 dialog Create");
                        witness.submit(Map.of("name", "Smoke Island " + i, "visibility", "public"));
                        execute("wait 12 menu Server progress");
                        execute("close");
                    }
                    return "Created 28 public entries through the template dialog";
                }
                case "bridge-supplies" -> {
                    for (var b : bots) {
                        await(12, b::openChest, true);
                        await(12, b::menuReady, true);
                        b.loot(1);
                        await(10, () -> b.hasCarried(1), true);
                        b.closeMenu();
                        b.startBridging();
                    }
                    return "Both islands supplied stone through chest inventories";
                }
                case "place-floor" -> {
                    var offsets = arg.split(" +");
                    int slot = Integer.parseInt(offsets[0]);
                    int dx = Integer.parseInt(offsets[1]);
                    int dz = Integer.parseInt(offsets[2]);
                    try {
                        await(5, () -> witness.canPlaceOnFloor(dx, dz), true);
                    } catch (IllegalStateException failure) {
                        throw new IllegalStateException("Adjacent floor tile did not load", failure);
                    }
                    var placed = witness.placeOnFloor(slot, dx, dz);
                    try {
                        await(5, () -> witness.hasBlock(placed), true);
                    } catch (IllegalStateException failure) {
                        throw new IllegalStateException("No placement confirmed at " + placed, failure);
                    }
                    return witness.name + " placed a block at " + placed;
                }
                case "chest" -> {
                    System.out.println("E2E equipment setup");
                    await(10, witness::openChest, true);
                }
                case "loot" -> { await(8, witness::menuReady, true); int id = Integer.parseInt(arg);
                    witness.loot(id);
                    await(10, () -> witness.hasCarried(id), true); }
                case "equip-item" -> {
                    int id = Integer.parseInt(arg);
                    await(8, () -> {
                        for (int i = 9; i <= 44; i++) if (witness.inventoryHas(i, id)) { witness.equip(i); return true; }
                        return false;
                    }, true);
                }
                case "inventory" -> {
                    var parts = arg.split(" +");
                    await(8, () -> witness.inventoryHas(Integer.parseInt(parts[0]), Integer.parseInt(parts[1])), true);
                }
                case "consume", "shoot" -> {
                    witness.use(Integer.parseInt(arg));
                    Thread.sleep(words[0].equals("consume") ? 2200 : 1200);
                    witness.release();
                }
                case "wait", "fight" -> {
                    var args = arg.split(" +", 3);
                    int timeout = Integer.parseInt(args[0]);
                    boolean fight = words[0].equals("fight");
                    Pattern pattern = Pattern.compile(args[2], Pattern.CASE_INSENSITIVE);
                    Journal.Event[] found = {null};
                    int initialHits = meleeHits();
                    if (fight) {
                        // Queued attacks can decide the match before the spectator menu closes.
                        if (spectatorFightStartHits != null) {
                            initialHits = spectatorFightStartHits;
                            spectatorFightStartHits = null;
                        }
                        System.out.println("E2E combat started");
                    }
                    long[] lastAttack = {0};
                    long[] lastSummary = {System.nanoTime()};
                    await(timeout, () -> {
                        found[0] = witness.journal.find(cursor, args[1], pattern);
                        if (found[0] != null) return true;
                        if (fight && System.nanoTime() - lastAttack[0] > 45_000_000L) {
                            bots.forEach(b -> b.attack(true));
                            lastAttack[0] = System.nanoTime();
                            if (lastAttack[0] - lastSummary[0] >= TimeUnit.SECONDS.toNanos(10)) {
                                bots.forEach(b -> System.out.println(b.combatEvidence()));
                                lastSummary[0] = lastAttack[0];
                            }
                        }
                        return false;
                    }, !args[1].equals("disconnect"));
                    cursors.put(witness, found[0].index());
                    if (args[1].equals("disconnect")) offline.add(witness.name);
                    int hits = meleeHits() - initialHits;
                    if (fight && hits == 0) throw new IllegalStateException("Winner without observed player melee damage");
                    return found[0].channel() + " " + found[0].text() + (fight ? " · " + hits + " melee hits" : "");
                }
                case "absent" -> {
                    // The witness must not observe the pattern for the whole window, for example chat a mute blocked.
                    var args = arg.split(" +", 3);
                    int seconds = Integer.parseInt(args[0]);
                    Pattern pattern = Pattern.compile(args[2], Pattern.CASE_INSENSITIVE);
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
                    while (System.nanoTime() < deadline) {
                        var seen = witness.journal.find(cursor, args[1], pattern);
                        if (seen != null) throw new IllegalStateException("Unexpected " + seen.channel() + " " + seen.text());
                        connected();
                        Thread.sleep(50);
                    }
                    return "No " + args[1] + " matching " + args[2] + " within " + seconds + " s";
                }
                case "pause" -> {
                    int seconds = Integer.parseInt(arg);
                    if (seconds < 0 || seconds > 60) throw new IllegalArgumentException("Pause must be 0–60 s");
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
                    while (System.nanoTime() < deadline) {
                        connected();
                        Thread.sleep(50);
                    }
                    return "Paused " + seconds + " s";
                }
                case "shutdown" -> {
                    await(Integer.parseInt(arg), () -> bots.stream().allMatch(b -> b.disconnect != null) && listenerClosed(), false);
                    return "All clients disconnected and endpoint closed";
                }
                case "command" -> witness.command(arg);
                case "chat" -> witness.chat(arg);
                case "use" -> witness.use(Integer.parseInt(arg));
                case "click" -> {
                    await(5, witness::menuReady, true);
                    spaceClick(witness);
                    witness.click(Integer.parseInt(arg));
                }
                case "close" -> witness.closeMenu();
                case "attack" -> witness.attack(false);
                case "follow-knockback" -> {
                    await(5, witness::followKnockback, true);
                    return witness.name + " received an impulse from the server";
                }
                case "dig" -> {
                    var coordinates = arg.split(" +");
                    if (coordinates.length != 3) throw new IllegalArgumentException("Expected dig X Y Z");
                    var block = Vector3i.from(Integer.parseInt(coordinates[0]), Integer.parseInt(coordinates[1]),
                        Integer.parseInt(coordinates[2]));
                    await(8, () -> witness.dig(block, PlayerAction.START_DIGGING), true);
                    Thread.sleep(800);
                    witness.dig(block, PlayerAction.FINISH_DIGGING);
                }
                case "use-block" -> {
                    var a = arg.split(" +");
                    if (a.length != 4) throw new IllegalArgumentException("Expected use-block X Y Z FACE");
                    witness.useBlock(Vector3i.from(Integer.parseInt(a[0]), Integer.parseInt(a[1]), Integer.parseInt(a[2])),
                        Direction.valueOf(a[3]));
                }
                case "look" -> {
                    var a = arg.split(" +");
                    witness.look(Float.parseFloat(a[0]), Float.parseFloat(a[1]));
                }
                case "move" -> {
                    var a = arg.split(" +");
                    witness.move(Double.parseDouble(a[0]), Double.parseDouble(a[1]), Double.parseDouble(a[2]), true);
                }
                case "jump" -> {
                    for (double dy : new double[]{.42, .33, .25, .16, .08, 0, -.08, -.16, -.23, -.30, -.37, -.10}) {
                        witness.move(0, dy, 0, false);
                        Thread.sleep(50);
                    }
                    witness.move(0, 0, 0, true);
                }
                default -> throw new IllegalArgumentException("Unknown action " + line);
            }
            return witness.name;
        }

        /**
         * NexusCore drops menu clicks within {@code menus.click-cooldown-millis} (160 ms) of the previous one, and a
         * menu opened by one click can arrive sooner than that. Space clicks like a person so none is silently ignored.
         */
        void spaceClick(Bot bot) throws InterruptedException {
            long wait = lastClick.getOrDefault(bot.name, 0L) + CLICK_SPACING_NANOS - System.nanoTime();
            if (wait > 0) Thread.sleep(wait / 1_000_000 + 1);
            lastClick.put(bot.name, System.nanoTime());
        }

        boolean listenerClosed() {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 500);
                return false;
            } catch (ConnectException refused) { return true; }
            catch (IOException other) { throw new UncheckedIOException(other); }
        }
    }
}
