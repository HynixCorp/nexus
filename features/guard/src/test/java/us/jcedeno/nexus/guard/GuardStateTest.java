package us.jcedeno.nexus.guard;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.core.status.RankedResultReview;
import us.jcedeno.nexus.game.MatchResultOutbox;
import us.jcedeno.nexus.proto.v1.MatchResult;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;

class GuardStateTest {
    @RegisterExtension static final PaperExtension paper = new PaperExtension();

    @Test void onlineExemptionExtendsGraceAndDropsPriorEvidence() {
        paper.enable(owner -> FakeNexusApi.install(owner, new FakeNexusApi.Context("duels",
            ServerKind.SERVER_KIND_MINIGAME, 16, Optional.empty(), Map.of()), true));
        var guard = org.mockbukkit.mockbukkit.MockBukkit.loadSimple(GuardPlugin.class);
        // The harness manually advances ticks without running the server sampler.
        guard.getConfig().set("latency.maximum-tick-ms", 60000);
        guard.policy = new GuardPolicy(guard.getConfig());
        var p = paper.server().addPlayer("Runner");
        // Step the logical clock directly; this test exercises admission, not background probes.
        guard.observe(p);
        guard.tick += guard.policy.recovery + 1;
        var before = guard.observe(p);
        assertThat(before).isNotNull();
        var service = paper.server().getServicesManager().load(GuardExemptions.class);
        service.exempt(p.getUniqueId(), 80);
        service.exempt(p.getUniqueId(), 5);
        guard.tick += 79;
        assertThat(guard.motionExempt(p)).as("combat checks against an exempt target").isTrue();
        assertThat(guard.observe(p)).isNull();
        guard.tick++;
        assertThat(guard.motionExempt(p)).isFalse();
        assertThat(guard.observe(p)).isNotNull().isNotSameAs(before);
        assertThat(guard.policy.kick || guard.policy.flag).isFalse();
        var after = guard.observe(p);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        guard.check(p, after, Check.SPEED, () -> {
            calls.incrementAndGet();
            java.util.concurrent.locks.LockSupport.parkNanos(4_000_000L);
            return 0;
        });
        guard.check(p, after, Check.SPEED, calls::incrementAndGet);
        assertThat(calls.get()).isOne();
        guard.check(p, after, Check.STEP, calls::incrementAndGet);
        assertThat(calls.get()).isEqualTo(2);
    }

    @Test void replayRecordedClientMeasurements() throws Exception {
        var levels = new java.util.HashMap<String, Observations.Level>();
        var seen = java.util.EnumSet.noneOf(Check.class);
        int maxRtt = 0;
        var policy = PaperTraceTest.defaults();
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(
                getClass().getResourceAsStream("/mac-mini.trace"), java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line : reader.lines().filter(s -> !s.isBlank() && !s.startsWith("#")).toList()) {
                var fields = line.split(" ");
                var check = Check.valueOf(fields[2].toUpperCase(java.util.Locale.ROOT).replace('-', '_'));
                var rule = policy.rules.get(check);
                var level = levels.computeIfAbsent(String.join("/",fields[0],fields[1],fields[2]), k -> new Observations.Level());
                int rtt = Integer.parseInt(fields[5]);
                maxRtt = Math.max(maxRtt, rtt);
                var vl = level.sample(Double.parseDouble(fields[4]), rule.limit() * (1 + rtt/350.0),
                    rule.buffer(), policy.decay, Long.parseLong(fields[3]));
                assertThat(vl).as(line).isZero();
                seen.add(check);
            }
        }
        assertThat(maxRtt).isGreaterThanOrEqualTo(150);
        assertThat(seen).contains(Check.SPEED, Check.ATTACK_RATE, Check.TIMER, Check.MULTI_TARGET);
    }

    @Test void decayAndBufferReset() {
        var level = new Observations.Level();
        assertThat(level.sample(5, 2, 2, .5, 1000)).isZero();
        assertThat(level.sample(5, 2, 2, .5, 1010)).isEqualTo(1);
        assertThat(level.sample(5, 2, 2, .5, 1020)).isZero();
        assertThat(level.sample(5, 2, 2, .5, 10000)).isZero();
        assertThat(level.sample(5, 2, 2, .5, 10010)).isEqualTo(1);
    }

    @Test void rankedFlagFrozenIntoSubmittedResultOnlyForRosterAndMatchInterval() {
        paper.enable(plugin -> {
            var api = FakeNexusApi.install(plugin, new FakeNexusApi.Context("duels", ServerKind.SERVER_KIND_MINIGAME,
                16, Optional.empty(), Map.of()), true);
            var id = paper.server().addPlayer().getUniqueId().toString();
            var bystander = paper.server().addPlayer().getUniqueId().toString();
            var flags = new MatchFlags(8);
            paper.server().getServicesManager().register(RankedResultReview.class, flags, plugin, ServicePriority.Normal);
            var result = MatchResult.newBuilder().setMode("ranked").setGameType("duels").setResultId("round")
                .setDurationSeconds(60).addParticipants(PlayerRef.newBuilder().setUuid(id)).build();
            Instant now = Instant.now();
            flags.mark(bystander, now);
            flags.mark(id, now.minusSeconds(90));
            assertThat(flags.flaggedParticipant(result, now)).isEmpty();
            flags.mark(id, now.minusSeconds(5));
            assertThat(flags.flaggedParticipant(result.toBuilder().setMode("solo").build(), now)).isEmpty();
            new MatchResultOutbox(plugin, api.status(), 0).submit(result);
            assertThat(api.status().results()).singleElement().satisfies(sent -> {
                assertThat(sent.getReviewParticipantUuid()).isEqualTo(id);
                assertThat(sent.hasFinishedAt()).isTrue();
            });
        });
    }
}
