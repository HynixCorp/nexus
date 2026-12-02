package us.jcedeno.nexus.bots;

import java.util.concurrent.TimeUnit;

/** Exercises the timer detector with the harness client in an isolated loopback fixture. */
public final class TimerClient {
    public static void main(String[] args) throws Exception {
        try (var bot = new Bot("NexusTimer", "127.0.0.1", Integer.parseInt(args[0]))) {
            bot.session.connect(false);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(35);
            while (System.nanoTime() < deadline && bot.disconnect == null) {
                bot.tick();
                Thread.sleep(22);
            }
            if (bot.disconnect != null || !bot.ready) throw new IllegalStateException("Fixture client disconnected: " + bot.disconnect);
        }
    }
}
