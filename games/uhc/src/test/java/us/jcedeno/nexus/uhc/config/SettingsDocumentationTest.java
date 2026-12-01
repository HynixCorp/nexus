package us.jcedeno.nexus.uhc.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** Keeps docs/games/uhc.md in step with the bundled rule defaults. */
class SettingsDocumentationTest {
    @Test void everyRuleIsDocumentedWithItsBundledDefault() throws Exception {
        Path document = Path.of("..", "..", "docs", "games", "uhc.md");
        assumeTrue(Files.isRegularFile(document), "the repository docs are not next to this module");
        String text = Files.readString(document);
        var bundled = SettingsFixtures.yaml();
        for (Rule rule : Rule.values()) {
            String value = bundled.getString(rule.key(), rule == Rule.AUTO_START ? "false" : null);
            assertThat(value).as("bundled default for %s", rule.key()).isNotNull();
            String cell = value.isEmpty() ? "blank" : "`" + value + "`";
            assertThat(text).as("documentation row for %s", rule.key()).contains("| `" + rule.key() + "` | " + cell + " |");
        }
    }
}
