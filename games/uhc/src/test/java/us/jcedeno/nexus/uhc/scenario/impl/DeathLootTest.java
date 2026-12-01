package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.uhc.combat.UhcDeathLootEvent;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DeathLootTest {
    @Test void offlineVictimReceivesScenarioLootInTheSharedDropList() {
        var context = mock(ScenarioContext.class);
        var plugin = mock(Plugin.class);
        var world = mock(World.class);
        when(context.plugin()).thenReturn(plugin);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(context.started()).thenReturn(true);
        when(context.matchWorld(world)).thenReturn(true);
        var victim = mock(Participant.class);
        when(victim.player()).thenReturn(Optional.empty());
        var killer = mock(Participant.class);
        var head = mock(ItemStack.class);
        when(context.goldenHead()).thenReturn(head);
        var scenario = new GoldenRetriever();
        scenario.enable(context);
        var existing = mock(ItemStack.class);
        var drops = new ArrayList<>(List.of(existing));

        var event = new UhcDeathLootEvent(context, new Location(world, 0, 64, 0), victim, killer, drops);
        scenario.death(event);

        assertThat(event.killer()).contains(killer);
        assertThat(event.victim()).isSameAs(victim);
        assertThat(drops).containsExactly(existing, head);

        scenario.death(new UhcDeathLootEvent(context, new Location(mock(World.class), 0, 64, 0),
                victim, killer, drops));
        assertThat(drops).containsExactly(existing, head);
    }
}
