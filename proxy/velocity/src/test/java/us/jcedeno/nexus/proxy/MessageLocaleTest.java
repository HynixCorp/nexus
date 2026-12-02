package us.jcedeno.nexus.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.velocitypowered.api.proxy.Player;
import java.nio.file.Path;
import java.util.Locale;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MessageLocaleTest {
    @Test void selectsMarketForTheRecipientAndFallsBackWhenUnknown(@TempDir Path dir) throws Exception {
        var messages = Messages.load(dir);
        var player = mock(Player.class);
        var plain = PlainTextComponentSerializer.plainText();
        when(player.getEffectiveLocale()).thenReturn(Locale.forLanguageTag("es-MX"));
        assertThat(plain.serialize(messages.forSource(player).get("unavailable"))).isEqualTo("Este servidor no está disponible.");
        when(player.getEffectiveLocale()).thenReturn(Locale.JAPAN);
        assertThat(messages.forSource(player).get("unavailable")).isEqualTo(messages.get("unavailable"));
    }
}
