package us.jcedeno.nexus.proxy;

import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import java.time.Duration;
import java.util.*;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import us.jcedeno.nexus.proto.v1.*;
import static us.jcedeno.nexus.proto.v1.ServerPhase.*;

/** Tracks pending transfers by Velocity player session. All transitions and bar cleanup are serialized. */
final class WakeQueue {
    private record Entry(WakeState state, BossBar bar, ServerPhase phase, boolean staged) {}
    private final Map<Player, Entry> waiting = new HashMap<>();
    private final ServerRegistry registry;

    WakeQueue(ServerRegistry registry) { this.registry = registry; }

    synchronized void begin(Player p, String host, ResolveHostResponse reply, ProxySettings config, Messages lang, boolean staged) {
        cancel(p);
        var server = reply.getServer();
        Duration eta = reply.getEstimatedReadySeconds() > 0 ? Duration.ofSeconds(reply.getEstimatedReadySeconds()) : config.estimate();
        var wake = new WakeState(server.getId(), server.getDisplayName(), host, System.nanoTime(), config.wakeTimeout(), eta);
        var bar = BossBar.bossBar(label(lang.forSource(p), wake, server.getPhase()), 0, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        waiting.put(p, new Entry(wake, bar, server.getPhase(), staged));
        if (staged) p.showBossBar(bar);
    }

    synchronized void lifecycle(ServerLifecycleEvent e, Messages lang) {
        var phase = e.getChange().equals("deleted") ? SERVER_PHASE_TERMINATED : e.getServer().getPhase();
        for (var p : List.copyOf(waiting.keySet())) {
            var old = waiting.get(p);
            if (!old.state().serverId().equals(e.getServer().getId())) continue;
            waiting.put(p, new Entry(old.state(), old.bar(), phase, old.staged()));
            advance(p, lang);
        }
    }

    synchronized void tick(Messages lang) {
        for (var p : List.copyOf(waiting.keySet())) advance(p, lang);
    }

    synchronized void arrived(Player p, Messages lang) {
        var old = waiting.get(p);
        if (old == null) return;
        if (!old.staged()) {
            waiting.put(p, new Entry(old.state(), old.bar(), old.phase(), true));
            p.showBossBar(old.bar());
        }
        advance(p, lang);
    }

    private void advance(Player p, Messages lang) {
        var entry = waiting.get(p);
        if (entry == null) return;
        if (!p.isActive()) { cancel(p); return; }
        var wake = entry.state();
        Optional<RegisteredServer> target = registry.ready(wake.serverId());
        var phase = target.isPresent() ? SERVER_PHASE_READY : entry.phase();
        long now = System.nanoTime();
        switch (wake.step(phase, entry.staged() && p.getCurrentServer().isPresent(), now)) {
            case TRANSFER -> target.ifPresent(server -> {
                cancel(p);
                p.createConnectionRequest(server).connect().whenComplete((result, failure) -> {
                    if (p.isActive() && (failure != null || !result.isSuccessful())) retry(p, wake, lang);
                });
            });
            case RETRY -> { cancel(p); retry(p, wake, lang); }
            case WAIT -> entry.bar().name(label(lang.forSource(p), wake, phase)).progress(wake.progress(now));
        }
    }

    private static Component label(Messages lang, WakeState state, ServerPhase phase) {
        String key = switch (phase) {
            case SERVER_PHASE_PENDING -> "phase-pending";
            case SERVER_PHASE_RESTORING -> "phase-restoring";
            case SERVER_PHASE_STARTING -> "phase-starting";
            case SERVER_PHASE_HIBERNATED -> "phase-hibernated";
            case SERVER_PHASE_READY -> "phase-ready";
            default -> "phase-unspecified";
        };
        return lang.get("wake", "name", state.name(), "phase", net.kyori.adventure.text.serializer.plain
                .PlainTextComponentSerializer.plainText().serialize(lang.get(key)));
    }

    private static void retry(Player p, WakeState state, Messages lang) {
        p.sendMessage(lang.forSource(p).get("retry", "name", state.name(), "host", state.host()));
    }

    synchronized void cancel(Player p) {
        var old = waiting.remove(p);
        if (old != null && old.staged()) p.hideBossBar(old.bar());
    }

    synchronized void close() { List.copyOf(waiting.keySet()).forEach(this::cancel); }
}
