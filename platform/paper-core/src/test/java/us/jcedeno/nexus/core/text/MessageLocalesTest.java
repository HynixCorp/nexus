package us.jcedeno.nexus.core.text;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Locale;
import java.util.UUID;
import java.util.logging.Logger;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MessageLocalesTest {
    @Test void localeVariantsAndCardinalRules() {
        assertThat(MessageLocales.candidates(Locale.CANADA_FRENCH)).containsExactly("fr_CA", "fr", "fr_FR", "en_US");
        assertThat(MessageLocales.cardinal(Locale.FRANCE, 0)).isEqualTo("one");
        assertThat(MessageLocales.cardinal(Locale.forLanguageTag("pt-BR"), 0)).isEqualTo("one");
        assertThat(MessageLocales.cardinal(Locale.GERMANY, 0)).isEqualTo("other");
        assertThat(MessageLocales.cardinal(Locale.FRANCE, 1_000_000)).isEqualTo("many");
    }

    @Test void effectiveLanguageAppliesPerKeyAndUsesFallbackPluralRule(@TempDir Path dir) {
        var plugin = mock(Plugin.class);
        when(plugin.getName()).thenReturn("Test");
        when(plugin.getDataFolder()).thenReturn(dir.toFile());
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(plugin.getResource("lang/en_US.yml")).thenAnswer(i -> bytes("hello: Hello\npoints:\n  one: '<count> point'\n  other: '<count> points'"));
        when(plugin.getResource("lang/es_ES.yml")).thenAnswer(i -> bytes("hello: ¡Hola!"));
        when(plugin.getResource("lang/fr_FR.yml")).thenAnswer(i -> bytes("hello: Salut"));
        var messages = new YamlMessages(plugin);
        var player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.locale()).thenReturn(Locale.forLanguageTag("es-MX"));
        var plain = PlainTextComponentSerializer.plainText();
        assertThat(plain.serialize(messages.translate(player, "hello"))).isEqualTo("¡Hola!");
        messages.override(player, "fr_FR");
        assertThat(plain.serialize(messages.translate(player, "hello"))).isEqualTo("Salut");
        assertThat(plain.serialize(messages.plural(player, "points", 0))).isEqualTo("0 points");
        messages.override(player, "auto");
        assertThat(plain.serialize(messages.translate(player, "hello"))).isEqualTo("¡Hola!");
        when(player.locale()).thenReturn(Locale.JAPAN);
        assertThat(plain.serialize(messages.translate(player, "hello"))).isEqualTo("Hello");
    }

    private static ByteArrayInputStream bytes(String text) {
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }
}
