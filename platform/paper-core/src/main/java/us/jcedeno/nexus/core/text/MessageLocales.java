package us.jcedeno.nexus.core.text;

import java.text.NumberFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;

/** Language identifiers and integer cardinal rules shared by Paper message loaders. */
public final class MessageLocales {
    static final List<String> BUNDLES = List.of("en_US", "es_ES", "pt_BR", "fr_FR", "de_DE");

    private MessageLocales() {}

    static Locale supported(String tag) {
        Locale locale = Locale.forLanguageTag(tag.replace('_', '-'));
        return switch (locale.getLanguage()) {
            case "en" -> Locale.US;
            case "es" -> Locale.forLanguageTag("es-ES");
            case "pt" -> Locale.forLanguageTag("pt-BR");
            case "fr" -> Locale.FRANCE;
            case "de" -> Locale.GERMANY;
            default -> null;
        };
    }

    /** Tries a regional bundle, language-only overrides, the shipped market and English. */
    public static List<String> candidates(Locale locale) {
        var ids = new LinkedHashSet<String>();
        if (!locale.getCountry().isEmpty()) ids.add(locale.getLanguage() + "_" + locale.getCountry());
        ids.add(locale.getLanguage());
        Locale bundled = supported(locale.getLanguage());
        if (bundled != null) ids.add(bundled.toString());
        ids.add("en_US");
        return List.copyOf(ids);
    }

    static String cardinal(Locale locale, long count) {
        String language = locale.getLanguage();
        if ((language.equals("fr") || language.equals("pt") || language.equals("es"))
                && count != 0 && count % 1_000_000 == 0) return "many";
        if (count == 0 && (language.equals("fr") || language.equals("pt") && !locale.getCountry().equals("PT"))) return "one";
        return count == 1 || count == -1 ? "one" : "other";
    }

    static TagResolver countTags(Locale locale, long count, TagResolver[] values) {
        return TagResolver.builder().resolvers(values)
            .resolver(Placeholder.unparsed("count", NumberFormat.getIntegerInstance(locale).format(count))).build();
    }
}
