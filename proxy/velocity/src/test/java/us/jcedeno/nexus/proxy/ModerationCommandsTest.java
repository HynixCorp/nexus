package us.jcedeno.nexus.proxy;

import java.nio.file.Path;
import java.util.Map;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.event.HoverEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.assertj.core.api.Assertions.*;

class ModerationCommandsTest {
    private static final String UUID = "827a9d10-dcdb-3541-b7fb-fc63105384cf";
    private static final PlainTextComponentSerializer TEXT = PlainTextComponentSerializer.plainText();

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

    @Test void acceptsOnlyCompleteUuidsAndCanonicalizesThem() {
        assertThat(ModerationCommands.canonicalUuid(UUID.toUpperCase())).contains(UUID);
        assertThat(ModerationCommands.canonicalUuid("NexusBot02")).isEmpty();
        assertThat(ModerationCommands.canonicalUuid("1-2-3-4-5")).isEmpty();
    }

    @Test void namesTheTargetAndKeepsTheUuidOnHover() {
        Component label = new ModerationCommands.Target(UUID, "NexusBot02").label();
        assertThat(TEXT.serialize(label)).isEqualTo("NexusBot02");
        assertThat(label.hoverEvent()).isEqualTo(HoverEvent.showText(Component.text(UUID)));
        assertThat(label.clickEvent()).isEqualTo(ClickEvent.copyToClipboard(UUID));
    }

    @Test void fallsBackToTheUuidWhenNoSourceKnowsTheName() {
        Component label = new ModerationCommands.Target(UUID, null).label();
        assertThat(TEXT.serialize(label)).isEqualTo(UUID);
        assertThat(label.hoverEvent()).isNull();
    }

    @Test void keepsTheNameOnlyForThePlayerTheServiceConfirmed() {
        var target = new ModerationCommands.Target(UUID, "NexusBot02");
        assertThat(target.about(UUID.toUpperCase())).isSameAs(target);
        assertThat(target.about("")).isSameAs(target);
        String other = "4eb0052e-59c2-440a-aa2b-b8559ad187eb";
        assertThat(target.about(other)).isEqualTo(new ModerationCommands.Target(other, ""));
    }

    @Test void rendersConfirmationsWithTheUsername(@TempDir Path dir) throws Exception {
        var messages = Messages.load(dir);
        var target = new ModerationCommands.Target(UUID, "NexusBot02");
        Component issued = messages.get("moderation-issued", Map.of("player", target.label()), "kind", "mute", "id", "p-1");
        assertThat(TEXT.serialize(issued)).isEqualTo("Issued mute for NexusBot02. p-1").doesNotContain(UUID);
        Component revoked = messages.get("moderation-revoked", Map.of("player", target.label()), "count", "1");
        assertThat(TEXT.serialize(revoked)).isEqualTo("Revoked 1 punishment(s) for NexusBot02.");
        Component literal = messages.get("moderation-issued", Map.of("player", Component.text("<red>x")), "kind", "ban", "id", "p-2");
        assertThat(TEXT.serialize(literal)).contains("<red>x");
    }
}
