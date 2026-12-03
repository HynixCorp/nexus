package us.jcedeno.nexus.guard;

import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import us.jcedeno.nexus.client.ConnectTransport;
import us.jcedeno.nexus.client.ControlPlaneAccess;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.status.RankedResultReview;
import us.jcedeno.nexus.proto.v1.CreateReportRequest;
import us.jcedeno.nexus.proto.v1.CreateReportResponse;
import us.jcedeno.nexus.proto.v1.ReportCategory;

/** Server-thread owner for evidence windows, game exemptions, staff alerts and optional actions. */
public class GuardPlugin extends JavaPlugin implements GuardExemptions, Listener {
    static final class Session {
        Observations data;
        long exemptUntil, motionUntil, nextAlert, nextProbe;
        int transactionMs;
        volatile long probeFinishedNanos;
        boolean awaitingProbe;
        long probeSent;
        final int[] traces = new int[Check.values().length];
    }

    private final Map<UUID, Session> sessions = new HashMap<>();
    private final MatchFlags flags = new MatchFlags(8192);
    private final long[] spent = new long[Check.values().length], suspended = new long[Check.values().length];
    private NamespacedKey cookie;
    private NexusApi api;
    private ConnectTransport transport;
    private boolean trace;
    private long lastTickNanos, recoveryUntil;
    long tick;
    GuardPolicy policy;
    private GrimBridge grim;

    @Override public void onEnable() {
        saveDefaultConfig();
        policy = new GuardPolicy(getConfig());
        api = NexusApi.get();
        api.messages().registerBundle(this);
        cookie = new NamespacedKey(this, "latency");
        trace = Boolean.getBoolean("nexus.guard.trace");
        var access = ControlPlaneAccess.fromEnvironment(System.getenv());
        if (!api.standalone() && access.authorized()) {
            transport = new ConnectTransport(access.url(), access.token(), Duration.ofSeconds(3));
        }
        var signals = new PaperSignals(this);
        var plugins = getServer().getPluginManager();
        plugins.registerEvents(this, this);
        plugins.registerEvents(signals, this);
        var services = getServer().getServicesManager();
        services.register(GuardExemptions.class, this, this, ServicePriority.Normal);
        services.register(RankedResultReview.class, (result, end) -> {
            var flagged = flags.flaggedParticipant(result, end);
            flagged.ifPresent(player -> {
                String detail = "Ranked review server=" + api.context().serverId() + " result=" + result.getResultId()
                    + " participant=" + player;
                getLogger().warning(detail);
                notifyStaff(player, detail);
                report(player, detail);
            });
            return flagged;
        }, this, ServicePriority.Normal);
        grim = GrimBridge.connect(this);
        lastTickNanos = System.nanoTime();
        getServer().getScheduler().runTaskTimer(this, () -> {
            long now = System.nanoTime();
            tick++;
            if (now - lastTickNanos > policy.maxTick * 1_000_000L) recoveryUntil = tick + policy.recovery;
            lastTickNanos = now;
            Arrays.fill(spent, 0);
            if (grim != null) grim.drain();
            for (Player player : Bukkit.getOnlinePlayers()) {
                Session s = session(player);
                latency(player, s, now);
                var data = observe(player);
                if (data != null) signals.motionTick(player, data);
            }
        }, 1, 1);
    }

    @Override public void onDisable() {
        if (grim != null) grim.close();
        if (transport != null) transport.close();
        sessions.clear();
    }

    private Session session(Player p) {
        return sessions.computeIfAbsent(p.getUniqueId(), id -> {
            var s = new Session();
            s.exemptUntil = tick + policy.recovery;
            s.nextProbe = tick + Math.floorMod(id.hashCode(), policy.probe);
            return s;
        });
    }

    @Override public void exempt(UUID id, int ticks) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Call on the Paper thread");
        var p = Bukkit.getPlayer(id);
        if (p != null && ticks > 0) {
            var s = session(p);
            s.exemptUntil = Math.max(s.exemptUntil, tick + ticks);
            s.data = null;
        }
    }

    void impulse(Player p) { session(p).motionUntil = tick + policy.grace; }

    boolean motionExempt(Player p) {
        var state = session(p);
        return tick < state.motionUntil || tick < state.exemptUntil;
    }

    private void latency(Player p, Session s, long now) {
        if (s.awaitingProbe) {
            long completed = s.probeFinishedNanos;
            if (completed == 0) return;
            if (completed < 0) {
                // Some protocol clients omit optional cookie replies. Stop issuing requests to
                // this connection, discard the uncertain interval, and use Paper keep-alive RTT.
                s.nextProbe = Long.MAX_VALUE;
                s.exemptUntil = Math.max(s.exemptUntil, tick + policy.recovery);
            }
            s.transactionMs = completed < 0 ? 0
                : (int)Math.min(60000, (completed - s.probeSent) / 1_000_000);
            s.awaitingProbe = false;
        }
        if (tick < s.nextProbe) return;
        s.nextProbe = tick + policy.probe;
        s.probeSent = now;
        s.probeFinishedNanos = 0;
        s.awaitingProbe = true;
        // Completion can run on the connection thread. Never access Bukkit there.
        p.retrieveCookie(cookie).orTimeout(2, TimeUnit.SECONDS).whenComplete((unused, failure) ->
            s.probeFinishedNanos = failure == null ? System.nanoTime() : -1);
    }

    private int ping(Player p, Session s) {
        int outstanding = s.awaitingProbe ? (int)Math.min(60000, (System.nanoTime() - s.probeSent) / 1_000_000) : 0;
        return Math.max(Math.max(s.transactionMs, p.getPing()), outstanding);
    }

    Observations observe(Player p) {
        var s = session(p);
        if (tick < s.exemptUntil || tick < recoveryUntil || p.isDead() ||
            (p.getGameMode() != GameMode.SURVIVAL && p.getGameMode() != GameMode.ADVENTURE) ||
            ping(p, s) > policy.maxPing || System.nanoTime() - lastTickNanos > policy.maxTick * 1_000_000L) {
            s.data = null;
            return null;
        }
        if (s.data == null) s.data = new Observations(p.getUniqueId());
        return s.data;
    }

    void check(Player p, Observations data, Check check, DoubleSupplier measure) {
        int i = check.ordinal();
        var rule = policy.rules.get(check);
        if (!rule.enabled() || tick < suspended[i]) return;
        var s = sessions.get(data.player);
        // An earlier check in this event may have disconnected or exempted the player.
        if (s == null || s.data != data) return;
        long start = System.nanoTime();
        double raw = measure.getAsDouble();
        int ms = ping(p, s);
        double limit = rule.limit() * (1 + ms / 350.0);
        double level = data.levels[i].sample(raw, limit, rule.buffer(), policy.decay, start / 1_000_000);
        spent[i] += System.nanoTime() - start;
        if (spent[i] > rule.budgetNanos()) {
            suspended[i] = tick + policy.suspend;
            getLogger().warning("Suspending " + check.key + " for " + policy.suspend + " ticks after budget overrun");
            return;
        }
        if (trace && raw > 0 && s.traces[i] < 32) {
            s.traces[i]++;
            getLogger().info("TRACE " + p.getName() + " " + check.key + " " + (start / 1_000_000) + " " + raw + " " + ms);
        }
        if (trace && level > 0) getLogger().info("Guard violation " + check.key + " level=" + level);
        if (level < policy.alert) return;
        boolean high = level >= policy.action && rule.confidence() >= policy.minimumConfidence;
        if (high && policy.flag) flags.mark(p.getUniqueId().toString(), Instant.now());
        if (start >= s.nextAlert) {
            s.nextAlert = start + policy.cooldown * 1_000_000_000L;
            String evidence = String.format(Locale.ROOT,
                "%s value=%.2f limit=%.2f VL=%.1f confidence=%.2f keepalive=%dms transaction=%dms tick=%d",
                (check == Check.GRIM ? "grim/" + data.grimCheck : check.key), raw, limit, level, rule.confidence(), p.getPing(), s.transactionMs, tick);
            getLogger().warning("Guard alert " + p.getName() + " " + evidence);
            notifyStaff(p.getName(), evidence);
            report(p.getUniqueId().toString(), evidence);
        }
        if (high && policy.kick) p.kick(api.messages().translate(p, "NexusGuard:guard.kick"));
    }

    private void notifyStaff(String player, String detail) {
        for (Player staff : Bukkit.getOnlinePlayers()) {
            if (staff.hasPermission("nexus.moderation.reports.notify")) api.messages().send(staff, "NexusGuard:guard.alert",
                Placeholder.unparsed("player", player), Placeholder.unparsed("details", detail));
        }
    }

    private void report(String player, String evidence) {
        if (transport == null) return;
        var request = CreateReportRequest.newBuilder().setTargetUuid(player)
            .setServerId(api.context().serverId()).setGuardEvidence(true)
            .setCategory(ReportCategory.REPORT_CATEGORY_CHEATING).setMessage(evidence).build();
        transport.call("ModerationService", "CreateReport", request, CreateReportResponse.parser(), false)
            .exceptionally(error -> { getLogger().warning("Guard report delivery failed: " + error.getMessage()); return null; });
    }

    @EventHandler public void quit(PlayerQuitEvent e) { sessions.remove(e.getPlayer().getUniqueId()); }
}
