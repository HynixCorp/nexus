package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.proto.v1.Template;
import us.jcedeno.nexus.proto.v1.TemplateOption;

class TemplateFormTest {
    @Test
    void buildsEverySupportedInputAndSerializesMultiChoiceInSchemaOrder() {
        var template = Template.newBuilder()
            .addOptions(option("wakeOnPing", "bool", "true"))
            .addOptions(option("teams.size", "int", "2").setMin(1).setMax(4))
            .addOptions(option("difficulty", "enum", "normal").addAllChoices(List.of("easy", "normal", "hard")))
            .addOptions(option("uhc.scenarios", "multi_enum", "timber")
                .addAllChoices(List.of("cutclean", "timber", "haste")))
            .addOptions(option("world.name", "string", "Overworld")).build();
        var form = new TemplateForm(template, Map.of("teams.size", "3"));
        assertThat(form.options()).hasSize(5);
        assertThat(form.options().get(3).fields()).extracting(TemplateForm.Field::initial)
            .containsExactly("false", "true", "false");
        assertThat(form.read(ignored -> null)).containsAllEntriesOf(Map.of(
            "wakeOnPing", "true", "teams.size", "3", "difficulty", "normal", "uhc.scenarios", "timber", "world.name", "Overworld"));

        var submitted = new HashMap<>(Map.of("opt_0", "false", "opt_1", "4", "opt_2", "hard", "opt_4", "Event world"));
        submitted.putAll(Map.of("opt_3_2", "true", "opt_3_0", "true", "opt_3_1", "false"));
        assertThat(form.read(field -> submitted.get(field.id()))).containsExactlyInAnyOrderEntriesOf(Map.of(
            "wakeOnPing", "false", "teams.size", "4", "difficulty", "hard", "uhc.scenarios", "cutclean,haste", "world.name", "Event world"));
        assertThat(form.read(field -> field.type() == TemplateForm.Type.MULTIPLE ? "false" : null))
            .containsEntry("uhc.scenarios", "");
    }

    @Test
    void validatesPayloadAndToleratesAnOutOfRangeStoredValue() {
        var template = Template.newBuilder().addOptions(option("teams.size", "int", "2").setMin(1).setMax(4))
            .addOptions(option("difficulty", "enum", "normal").addChoices("normal")).build();
        var form = new TemplateForm(template, Map.of("teams.size", "30"));
        assertThat(form.read(ignored -> null)).containsEntry("teams.size", "4");
        assertThatThrownBy(() -> form.read(field -> field.type() == TemplateForm.Type.INTEGER ? "5" : null))
            .isInstanceOf(TemplateForm.InvalidOption.class).hasMessage("teams.size");
        assertThatThrownBy(() -> form.read(field -> field.type() == TemplateForm.Type.CHOICE ? "unsafe" : null))
            .isInstanceOf(TemplateForm.InvalidOption.class).hasMessage("difficulty");
    }

    @Test
    void handlesOmittedIntegerBoundsAndRejectsUnknownOrAmbiguousSchemas() {
        var unbounded = Template.newBuilder().addOptions(option("seed", "int", "")).build();
        var form = new TemplateForm(unbounded, Map.of());
        assertThat(form.read(field -> "-2000000000")).containsEntry("seed", "-2000000000");
        assertThat(form.read(ignored -> null)).containsEntry("seed", "0");
        var duplicate = unbounded.toBuilder().addOptions(option("seed", "string", "duplicate")).build();
        assertThatThrownBy(() -> new TemplateForm(duplicate, Map.of())).isInstanceOf(TemplateForm.InvalidOption.class);
        var unknown = Template.newBuilder().addOptions(option("new", "unexpected", "")).build();
        assertThatThrownBy(() -> new TemplateForm(unknown, Map.of())).isInstanceOf(TemplateForm.InvalidOption.class);
    }

    private static TemplateOption.Builder option(String key, String type, String initial) {
        return TemplateOption.newBuilder().setKey(key).setType(type).setDefaultValue(initial);
    }
}
