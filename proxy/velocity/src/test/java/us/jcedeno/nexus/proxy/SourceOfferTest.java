package us.jcedeno.nexus.proxy;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.velocitypowered.api.proxy.Player;
import java.nio.file.Path;
import java.util.Locale;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SourceOfferTest {
    @Test void offersTheConfiguredSourceAsAClickableLocalizedLink(@TempDir Path directory) throws Exception {
        String url = ProxyCommands.sourceUrl(" https://code.example/nexus/tree/deployed ");
        var messages = Messages.load(directory);
        var player = mock(Player.class);
        when(player.getEffectiveLocale()).thenReturn(Locale.FRANCE);
        var offer = ProxyCommands.sourceMessage(messages.forSource(player), url);
        assertThat(PlainTextComponentSerializer.plainText().serialize(offer)).isEqualTo("Code source " + url);
        assertThat(offer.clickEvent()).isEqualTo(ClickEvent.openUrl("https://code.example/nexus/tree/deployed"));
        assertThat(ProxyCommands.sourceUrl("javascript:example")).isEqualTo("https://github.com/HynixCorp/nexus");
    }
}
