package us.jcedeno.nexus.survival;

import static org.assertj.core.api.Assertions.assertThat;

import io.papermc.paper.event.player.PlayerSignCommandPreprocessEvent;
import java.util.List;
import java.util.Set;
import org.bukkit.block.sign.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class HostedSignCommandsTest {
    @Test
    void defaultRefusesEvenReadOnlyCommands() {
        var event = signClick("/list");
        new HostedSignCommands(List.of()).signCommand(event);
        assertThat(event.isCancelled()).isTrue();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/time query daytime", "/minecraft:time query daytime"})
    void allowedCommandsUseTheVanillaNamespace(String command) {
        var event = signClick(command);
        new HostedSignCommands(List.of("time query daytime")).signCommand(event);
        assertThat(event.isCancelled()).isFalse();
        assertThat(event.getMessage()).isEqualTo("/minecraft:time query daytime");
    }

    @ParameterizedTest
    @ValueSource(strings = {"/execute as @a run clear @s", "/time set night", "/list uuids",
        "/list\nstop", "/someplugin:list", "/time query day"})
    void signCommandsCannotAddArgumentsUseAliasesOrExpandTheSafeList(String command) {
        var event = signClick(command);
        new HostedSignCommands(List.of("list", "execute as @a run clear @s", "time set night")).signCommand(event);
        assertThat(event.isCancelled()).isTrue();
    }

    private static PlayerSignCommandPreprocessEvent signClick(String command) {
        // The policy handles the command without depending on a live player or block.
        return new PlayerSignCommandPreprocessEvent(null, command, Set.of(), null, Side.FRONT);
    }
}
