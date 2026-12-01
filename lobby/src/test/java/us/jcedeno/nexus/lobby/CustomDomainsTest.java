package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import us.jcedeno.nexus.proto.v1.PendingDomain;
import us.jcedeno.nexus.proto.v1.Server;

class CustomDomainsTest {
    private final Server world = Server.newBuilder().setId("srv-castle").setSlug("castle")
        .addHostnames("castle.play.example.com").addHostnames("mc.example.org").build();

    @Test void normalizesWhatAPlayerTypes() {
        assertThat(CustomDomains.normalize("  MC.Example.ORG. ")).contains("mc.example.org");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "localhost", "-mc.example.org", "mc..example.org", "mc.example.org/path", "mc_1.example.org", "exa mple.org"})
    void rejectsNamesThatAreNotHostnames(String input) {
        assertThat(CustomDomains.normalize(input)).isEmpty();
    }

    @Test void listsOnlyVerifiedCustomDomains() {
        assertThat(CustomDomains.verified(world, "castle.play.example.com")).containsExactly("mc.example.org");
        assertThat(CustomDomains.routed(world, "MC.example.org")).isTrue();
        // A pending claim or a challenge is not routed, so the server does not list it.
        assertThat(CustomDomains.routed(world, "pending.example.org")).isFalse();
    }

    @Test void fallsBackToTheControlPlaneLeaseForAnInvalidSetting() {
        assertThat(CustomDomains.leaseHours(48)).isEqualTo(48);
        assertThat(CustomDomains.leaseHours(0)).isEqualTo(CustomDomains.DEFAULT_LEASE_HOURS);
        assertThat(CustomDomains.leaseHours(-3)).isEqualTo(CustomDomains.DEFAULT_LEASE_HOURS);
        assertThat(CustomDomains.leaseHours(100_000)).isEqualTo(CustomDomains.DEFAULT_LEASE_HOURS);
    }

    @Test void classifiesPendingClaimsFromTheControlPlane() {
        assertThat(CustomDomains.claim(PendingDomain.newBuilder().setHostname("a.example.org").build()))
            .isEqualTo(CustomDomains.Claim.PENDING);
        assertThat(CustomDomains.claim(PendingDomain.newBuilder().setChallenge(true).build()))
            .isEqualTo(CustomDomains.Claim.CHALLENGE);
        assertThat(CustomDomains.claim(PendingDomain.newBuilder().setVerified(true).setPlanBlocked(true).build()))
            .isEqualTo(CustomDomains.Claim.PAUSED);
        assertThat(CustomDomains.Claim.CHALLENGE.key()).isEqualTo("challenge");
    }

    @Test void roundsTheRemainingLeaseUp() {
        Instant now = Instant.parse("2026-12-01T10:00:00Z");
        assertThat(CustomDomains.hoursLeft(Timestamp.getDefaultInstance(), now)).isEmpty();
        assertThat(CustomDomains.hoursLeft(at(now.plusSeconds(72 * 3600)), now)).hasValue(72);
        assertThat(CustomDomains.hoursLeft(at(now.plusSeconds(90 * 60)), now)).hasValue(2);
        assertThat(CustomDomains.hoursLeft(at(now.plusSeconds(1)), now)).hasValue(1);
        assertThat(CustomDomains.hoursLeft(at(now.minusSeconds(60)), now)).hasValue(0);
    }

    private static Timestamp at(Instant instant) {
        return Timestamp.newBuilder().setSeconds(instant.getEpochSecond()).setNanos(instant.getNano()).build();
    }
}
