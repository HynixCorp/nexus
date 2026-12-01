package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
}
