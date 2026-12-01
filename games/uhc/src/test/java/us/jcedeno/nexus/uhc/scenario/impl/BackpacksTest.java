package us.jcedeno.nexus.uhc.scenario.impl;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import io.papermc.paper.command.brigadier.BasicCommand;
import io.papermc.paper.command.brigadier.CommandSourceStack;
import io.papermc.paper.command.brigadier.Commands;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import us.jcedeno.nexus.game.team.Team;
import us.jcedeno.nexus.uhc.command.MatchCommands;
import us.jcedeno.nexus.uhc.config.UhcSettings;
import us.jcedeno.nexus.uhc.match.UhcMatch;
import us.jcedeno.nexus.uhc.match.UhcSession;
import us.jcedeno.nexus.uhc.scenario.ScenarioManager;
import us.jcedeno.nexus.uhc.team.UhcTeams;
import us.jcedeno.nexus.uhc.ui.UhcText;

import static org.mockito.Mockito.*;

class BackpacksTest {
    @Test void registeredCommandOpensSingletonTeamStorageWithOnlyTheScenarioEnabled() throws CommandSyntaxException {
        UhcMatch match = mock(UhcMatch.class);
        ScenarioManager manager = mock(ScenarioManager.class);
        UhcSession session = mock(UhcSession.class);
        UhcTeams teams = mock(UhcTeams.class);
        UhcSettings settings = mock(UhcSettings.class);
        UhcText text = mock(UhcText.class);
        var storage = mock(us.jcedeno.nexus.uhc.team.Backpacks.class);
        when(match.scenarios()).thenReturn(manager);
        when(match.session()).thenReturn(session);
        when(match.rules()).thenReturn(settings);
        when(match.text()).thenReturn(text);
        when(match.backpacks()).thenReturn(storage);
        when(manager.enabled("backpacks")).thenReturn(true);
        when(session.teams()).thenReturn(teams);
        when(teams.teamSize()).thenReturn(1);

        Player player = mock(Player.class);
        UUID id = UUID.randomUUID();
        Team team = mock(Team.class);
        when(match.playing(player)).thenReturn(true);
        when(player.getUniqueId()).thenReturn(id);
        when(teams.teamOf(id)).thenReturn(Optional.of(team));
        var inventory = mock(Inventory.class);
        Component title = Component.text("Team Backpack");
        when(text.get(player, "menu.backpack")).thenReturn(title);
        when(storage.inventory(team, title)).thenReturn(inventory);
        var registrar = mock(Commands.class);
        new MatchCommands(match, null, null, null).register(registrar);
        var command = ArgumentCaptor.forClass(BasicCommand.class);
        verify(registrar).register(eq("backpack"), anyString(), eq(List.of("bp")), command.capture());
        var source = mock(CommandSourceStack.class);
        when(source.getSender()).thenReturn(player);

        command.getValue().execute(source, new String[0]);
        verify(player).openInventory(inventory);
    }
}
