package us.jcedeno.nexus.uhc.scenario.impl;

import java.util.Optional;
import java.util.UUID;
import org.bukkit.GameMode;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import us.jcedeno.nexus.game.event.ParticipantEliminatedEvent;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import us.jcedeno.nexus.game.GameSession;
import us.jcedeno.nexus.game.participant.Participant;
import us.jcedeno.nexus.uhc.scenario.ScenarioContext;

import static org.mockito.Mockito.*;

class NoCleanTest {
    private final ScenarioContext context = mock(ScenarioContext.class);
    private final GameSession session = mock(GameSession.class);
    private final NoClean scenario = new NoClean();

    @BeforeEach void enable() {
        var plugin = mock(Plugin.class);
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(context.plugin()).thenReturn(plugin);
        when(context.session()).thenReturn(session);
        when(context.started()).thenReturn(true);
        scenario.enable(context);
    }

    @Test void shieldExpiresAtDeadlineAndNeverProtectsASpectator() {
        Player killer = entrant();
        rewardKill(killer);
        when(context.elapsedSeconds()).thenReturn(19L);
        var early = hit(killer);
        verify(early).setCancelled(true);
        when(killer.getGameMode()).thenReturn(GameMode.SPECTATOR);
        verify(hit(killer), never()).setCancelled(true);
        when(killer.getGameMode()).thenReturn(GameMode.SURVIVAL);
        when(context.elapsedSeconds()).thenReturn(20L);
        verify(hit(killer), never()).setCancelled(true);
    }

    @Test void outgoingDamageRemovesProtectionAndTogglingClearsState() {
        Player killer = entrant();
        rewardKill(killer);
        EntityDamageByEntityEvent attack = mock(EntityDamageByEntityEvent.class);
        var source = mock(DamageSource.class);
        when(source.getCausingEntity()).thenReturn(killer);
        when(attack.getDamageSource()).thenReturn(source);
        Player target = entrant();
        when(attack.getEntity()).thenReturn(target);
        scenario.protect(attack);
        verify(hit(killer), never()).setCancelled(true);
        rewardKill(killer);
        scenario.disable();
        scenario.enable(context);
        verify(hit(killer), never()).setCancelled(true);
    }

    private void rewardKill(Player killer) {
        Participant victim = mock(Participant.class);
        when(victim.uuid()).thenReturn(UUID.randomUUID());
        var credited = session.participant(killer.getUniqueId()).orElseThrow();
        UUID killerId = killer.getUniqueId();
        when(credited.uuid()).thenReturn(killerId);
        when(credited.player()).thenReturn(Optional.of(killer));
        scenario.kill(new ParticipantEliminatedEvent(session, victim, GameSession.EliminationCause.KILLED, Optional.of(credited)));
    }

    private EntityDamageEvent hit(Player target) {
        var event = mock(EntityDamageEvent.class);
        when(event.getEntity()).thenReturn(target);
        scenario.protect(event);
        return event;
    }

    private Player entrant() {
        Player player = mock(Player.class);
        UUID uuid = UUID.randomUUID();
        var member = mock(Participant.class);
        when(player.getUniqueId()).thenReturn(uuid);
        when(session.participant(uuid)).thenReturn(Optional.of(member));
        when(member.state()).thenReturn(Participant.State.ALIVE);
        when(player.getGameMode()).thenReturn(GameMode.SURVIVAL);
        return player;
    }
}
