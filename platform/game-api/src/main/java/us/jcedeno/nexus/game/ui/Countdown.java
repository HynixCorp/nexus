package us.jcedeno.nexus.game.ui;

import java.time.Duration;
import java.util.Collection;
import java.util.function.LongFunction;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.title.Title;

/** Phase-owned tick countdown. Feed elapsed phase ticks and the current viewers; close on exit. */
public final class Countdown implements AutoCloseable {
    private final long durationTicks;
    private final LongFunction<Component> label;
    private final BossBar bar;
    private final java.util.Set<Audience> visible = new java.util.HashSet<>();

    public Countdown(Duration duration, LongFunction<Component> label, BossBar.Color color) {
        if (duration.isNegative()) throw new IllegalArgumentException("negative countdown");
        this.durationTicks = Math.ceilDiv(duration.toMillis(), 50L);
        this.label = label;
        bar = BossBar.bossBar(Component.empty(), 1f, color, BossBar.Overlay.PROGRESS);
    }

    /** Updates the bar for current viewers. Returns true at or after expiry. */
    public boolean tick(long elapsedTicks, Collection<? extends Audience> viewers) {
        long left = durationTicks - Math.clamp(elapsedTicks, 0, durationTicks);
        bar.name(label.apply(Math.ceilDiv(left, 20L)));
        bar.progress(durationTicks == 0 ? 0f : (float) left / durationTicks);
        visible.removeIf(viewer -> {
            if (viewers.contains(viewer)) return false;
            viewer.hideBossBar(bar);
            return true;
        });
        for (var viewer : viewers) if (visible.add(viewer)) viewer.showBossBar(bar);
        return left == 0;
    }

    public static void title(Audience viewer, Component title, Component subtitle, Duration stay) {
        viewer.showTitle(Title.title(title, subtitle, Title.Times.times(Duration.ZERO, stay, Duration.ofMillis(200))));
    }

    public void close() {
        visible.forEach(viewer -> viewer.hideBossBar(bar));
        visible.clear();
    }
}
