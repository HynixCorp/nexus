package us.jcedeno.nexus.bots;

import static org.assertj.core.api.Assertions.assertThat;

import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;

class PlainTextTest {
    @Test
    void keepsTranslationKeysAndArguments() {
        var banned = Component.translatable("multiplayer.disconnect.banned.reason", Component.text("release-ban"));
        assertThat(Bot.plain(banned)).isEqualTo("multiplayer.disconnect.banned.reason release-ban");
    }

    @Test
    void flattensNestedText() {
        var message = Component.text("Banned ").append(Component.text("NexusBot03")).append(Component.text(" from this world."));
        assertThat(Bot.plain(message)).isEqualTo("Banned NexusBot03 from this world.");
        assertThat(Bot.plain(null)).isEmpty();
    }
}
