package us.jcedeno.nexus.core;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class SourceOfferTest {
    @Test void usesCorrespondingSourceAndFallsBackForInvalidUrls() {
        String fork = "https://code.example/nexus/tree/8fa310d";
        assertThat(NexusCorePlugin.sourceUrl(" " + fork + " ")).isEqualTo(fork);
        for (String invalid : new String[] {null, "", "/tree/main", "javascript:example", "https://user@code.example/"}) {
            assertThat(NexusCorePlugin.sourceUrl(invalid)).isEqualTo("https://github.com/HynixCorp/nexus");
        }
    }
}
