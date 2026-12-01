package us.jcedeno.nexus.proxy;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ModerationCommandsTest {
    @Test void parsesDurationsAndRejectsOutOfRangeLengths() {
        assertThat(ModerationCommands.durationSeconds("15m")).isEqualTo(900);
        assertThat(ModerationCommands.durationSeconds("1W")).isEqualTo(604_800);
        for (String invalid : new String[]{"0s", "-1h", "1", "1h30m", "999999999w"}) {
            assertThatIllegalArgumentException().isThrownBy(() -> ModerationCommands.durationSeconds(invalid));
        }
    }

    @Test void parsesScopeAndEvidenceAndPreservesLiteralText() {
        var args = new String[]{"Alex", "--server=uhc-1", "--evidence=https://example.test/1", "--", "--literal", "<red>"};
        assertThat(ModerationCommands.details(args, 1, true))
                .isEqualTo(new ModerationCommands.Details("uhc-1", "https://example.test/1", "--literal <red>"));
        assertThatIllegalArgumentException().isThrownBy(() -> ModerationCommands.details(args, 1, false));
        assertThatIllegalArgumentException().isThrownBy(() ->
                ModerationCommands.details(new String[]{"Alex", "--server=bad/id", "reason"}, 1, true));
    }
}
