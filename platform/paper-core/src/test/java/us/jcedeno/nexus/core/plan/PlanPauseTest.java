package us.jcedeno.nexus.core.plan;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CompletionException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.Server;

class PlanPauseTest {
    private static final String OWNER_REFUSAL =
        "this server exceeds the owner's current plan; upgrade the plan or delete another server to use it";
    private final Server world = Server.newBuilder().setId("srv-castle").addTags("smp").build();
    private final Server paused = world.toBuilder().addTags(PlanPause.TAG).build();

    @Test void readsTheMarkerAndKeepsItOutOfTheTagLine() {
        assertThat(PlanPause.marks(world)).isFalse();
        assertThat(PlanPause.marks(paused)).isTrue();
        assertThat(PlanPause.visibleTags(paused)).containsExactly("smp");
        assertThat(PlanPause.visibleTags(Server.newBuilder().addTags(PlanPause.TAG).build())).isEmpty();
    }

    @Test void recognizesAnOwnerRefusalBeforeTheDirectoryShowsTheMarker() {
        var refusal = new CompletionException(new NexusRpcException("failed_precondition", OWNER_REFUSAL));
        assertThat(PlanPause.refused(refusal, world)).isTrue();
    }

    @Test void recognizesAGuestRefusalFromTheMarker() {
        var refusal = new NexusRpcException("failed_precondition", "server is unavailable to wake");
        assertThat(PlanPause.refused(refusal, paused)).isTrue();
        assertThat(PlanPause.refused(refusal, world)).isFalse();
    }

    @Test void leavesOtherFailuresToTheirOwnMessages() {
        assertThat(PlanPause.refused(new NexusRpcException("failed_precondition", "a terminated server cannot be restarted"), world)).isFalse();
        assertThat(PlanPause.refused(new NexusRpcException("permission_denied", OWNER_REFUSAL), paused)).isFalse();
        assertThat(PlanPause.refused(new NexusRpcException("failed_precondition", null), world)).isFalse();
        assertThat(PlanPause.refused(new IllegalStateException(OWNER_REFUSAL), paused)).isFalse();
    }

    @Test void offersOnlyAbsoluteHttpsUpgradeLinks() {
        assertThat(PlanPause.upgradeLink(" https://nexus.example/plans ")).contains("https://nexus.example/plans");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  ", "http://nexus.example/plans", "/plans", "https:///plans", "javascript:alert(1)", "https://bad host/"})
    void rejectsLinksThatAreNotHttps(String configured) {
        assertThat(PlanPause.upgradeLink(configured)).isEmpty();
    }

    @Test void treatsAMissingLinkAsUnconfigured() {
        assertThat(PlanPause.upgradeLink(null)).isEmpty();
    }
}
