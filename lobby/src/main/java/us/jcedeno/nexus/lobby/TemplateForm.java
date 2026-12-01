package us.jcedeno.nexus.lobby;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import us.jcedeno.nexus.proto.v1.Template;
import us.jcedeno.nexus.proto.v1.TemplateOption;

/** Builds a typed form and translates a submission back to template setting keys. */
final class TemplateForm {
    static final int TEXT_LIMIT = 4096;

    enum Type { BOOLEAN, INTEGER, TEXT, CHOICE, MULTIPLE }

    record Field(String id, String label, Type type, String initial, List<String> choices, int min, int max) {}

    record Option(TemplateOption schema, List<Field> fields) {}

    static final class InvalidOption extends IllegalArgumentException {
        InvalidOption(String label) { super(label); }
    }

    private final List<Option> options;

    TemplateForm(Template template, Map<String, String> overrides) {
        List<Option> fields = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (TemplateOption option : template.getOptionsList()) {
            if (option.getKey().isBlank() || !keys.add(option.getKey())) {
                throw new InvalidOption(label(option));
            }
            String initial = overrides.getOrDefault(option.getKey(), option.getDefaultValue());
            fields.add(new Option(option, fields(option, "opt_" + fields.size(), initial)));
        }
        options = List.copyOf(fields);
    }

    List<Option> options() {
        return options;
    }

    Map<String, String> read(Function<Field, String> answer) {
        Map<String, String> settings = new LinkedHashMap<>();
        for (Option option : options) {
            List<Field> fields = option.fields();
            Field first = fields.getFirst();
            String value;
            if (first.type() == Type.MULTIPLE) {
                List<String> selected = fields.stream()
                    .filter(field -> readBoolean(field, answer))
                    .map(field -> field.choices().getFirst()).toList();
                value = String.join(",", selected);
            } else {
                String raw = Optional.ofNullable(answer.apply(first)).orElse(first.initial());
                value = switch (first.type()) {
                    case BOOLEAN -> Boolean.toString(readBoolean(first, raw));
                    case INTEGER -> Integer.toString(integer(first, raw));
                    case CHOICE -> {
                        if (!first.choices().contains(raw)) throw new InvalidOption(first.label());
                        yield raw;
                    }
                    case TEXT -> {
                        if (raw.length() > TEXT_LIMIT) throw new InvalidOption(first.label());
                        yield raw;
                    }
                    case MULTIPLE -> throw new IllegalStateException("Handled as a group");
                };
            }
            settings.put(option.schema().getKey(), value);
        }
        return settings;
    }

    private List<Field> fields(TemplateOption option, String id, String initial) {
        String label = label(option);
        List<String> choices = option.getChoicesList().stream().filter(choice -> !choice.isBlank()).distinct().toList();
        return switch (option.getType()) {
            case "bool" -> List.of(field(id, label, Type.BOOLEAN, Boolean.toString(Boolean.parseBoolean(initial))));
            case "int" -> {
                boolean unbounded = option.getMin() == 0 && option.getMax() == 0;
                int min = unbounded ? Integer.MIN_VALUE : option.getMin();
                int max = unbounded ? Integer.MAX_VALUE : option.getMax();
                if (max < min) throw new InvalidOption(label);
                int start;
                try {
                    start = Math.clamp(Integer.parseInt(initial), min, max);
                } catch (NumberFormatException ignored) {
                    start = Math.clamp(0, min, max);
                }
                yield List.of(new Field(id, label, Type.INTEGER, Integer.toString(start), List.of(), min, max));
            }
            case "enum" -> {
                if (choices.isEmpty()) throw new InvalidOption(label);
                yield List.of(new Field(id, label, Type.CHOICE, choices.contains(initial) ? initial : choices.getFirst(),
                    choices, 0, 0));
            }
            case "multi_enum" -> {
                if (choices.isEmpty() || choices.stream().anyMatch(choice -> choice.contains(","))) {
                    throw new InvalidOption(label);
                }
                List<String> selected = Arrays.stream(initial.split(",")).map(String::strip).toList();
                List<Field> checkboxes = new ArrayList<>();
                for (String choice : choices) {
                    checkboxes.add(new Field(id + "_" + checkboxes.size(), choice, Type.MULTIPLE,
                        Boolean.toString(selected.contains(choice)), List.of(choice), 0, 0));
                }
                yield List.copyOf(checkboxes);
            }
            case "string" -> List.of(field(id, label, Type.TEXT, initial.substring(0, Math.min(TEXT_LIMIT, initial.length()))));
            default -> throw new InvalidOption(label);
        };
    }

    private static Field field(String id, String label, Type type, String initial) {
        return new Field(id, label, type, initial, List.of(), 0, 0);
    }

    private static boolean readBoolean(Field field, Function<Field, String> answer) {
        return readBoolean(field, Optional.ofNullable(answer.apply(field)).orElse(field.initial()));
    }

    private static boolean readBoolean(Field field, String raw) {
        return switch (raw) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new InvalidOption(field.label());
        };
    }

    private static int integer(Field field, String raw) {
        try {
            int value = Integer.parseInt(raw);
            if (value >= field.min() && value <= field.max()) return value;
        } catch (NumberFormatException ignored) {
            // Report the field label for malformed and out-of-range values alike.
        }
        throw new InvalidOption(field.label());
    }

    private static String label(TemplateOption option) {
        return option.getDisplayName().isBlank() ? option.getKey() : option.getDisplayName();
    }
}
