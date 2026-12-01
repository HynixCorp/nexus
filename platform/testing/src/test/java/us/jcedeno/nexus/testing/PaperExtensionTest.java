package us.jcedeno.nexus.testing;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.proto.v1.ServerKind;
import static org.assertj.core.api.Assertions.assertThat;

class PaperExtensionTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void bootsWithPaperRegistriesAndFindsTheFakeThroughBukkit() {
        paper.enable(plugin -> {
            var fake = FakeNexusApi.install(plugin, new FakeNexusApi.Context("test", ServerKind.SERVER_KIND_MINIGAME,
                12, Optional.empty(), Map.of("game.mode", "solo")), false);
            assertThat(NexusApi.get()).isSameAs(fake);
            assertThat(fake.context().setting("game.mode")).contains("solo");
        });
        assertThat(paper.server().addPlayer("Avery").isOnline()).isTrue();
    }
}
