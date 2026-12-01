package us.jcedeno.nexus.uhc.config;

import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class HostPresetsTest {
    @TempDir Path temporary;

    @Test void savesAndReplacesNamedRulesAndAllowlist() {
        var presets = new HostPresets(temporary.resolve("presets"));
        assertThat(presets.names()).isEmpty();
        var original = new HostPresets.Snapshot(Map.of(Rule.TEAM_MODE, "chosen", Rule.SCENARIOS, "noclean,timebomb",
                Rule.WHITELIST, "true"), Set.of("player_1", "2eac2c71-d062-4d2b-a475-8aaa10400523"));
        presets.save(" Friday-Cup ", original);
        assertThat(presets.names()).containsExactly("friday-cup");
        assertThat(presets.load("FRIDAY-CUP")).isEqualTo(original);

        var replacement = new HostPresets.Snapshot(Map.of(Rule.TEAM_MODE, "ffa"), Set.of());
        presets.save("friday-cup", replacement);
        assertThat(presets.load("friday-cup")).isEqualTo(replacement);
    }

    @Test void rejectsDirectoryTraversalAndUnknownPresets() {
        var presets = new HostPresets(temporary);
        assertThatIllegalArgumentException().isThrownBy(() -> presets.load("../other"));
        assertThatIllegalArgumentException().isThrownBy(() -> presets.load("missing")).withMessageContaining("Unknown preset");
    }
}
