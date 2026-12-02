package us.jcedeno.nexus.lifesteal;

import java.util.UUID;
import java.util.function.Consumer;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.damage.DamageSource;
import org.bukkit.entity.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.testing.PaperExtension;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class CombatTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final LifestealPlugin game = mock(LifestealPlugin.class);
    private final Player killer = mock(Player.class), victim = mock(Player.class);
    private final UUID attackerId = UUID.randomUUID(), victimId = UUID.randomUUID();
    private final Chunk chunk = mock(Chunk.class);
    private final Mannequin body = mock(Mannequin.class);
    private final CosmeticHooks hooks = mock(CosmeticHooks.class);
    private Combat combat;
    private Location at;

    @BeforeEach void encounter() {
        paper.enable(plugin -> {
            var api = mock(NexusApi.class);
            when(api.cosmetics()).thenReturn(hooks);
            Bukkit.getServicesManager().register(NexusApi.class, api, plugin, ServicePriority.Normal);
        });
        var world = mock(World.class);
        at = new Location(world, 80, 75, 40);
        when(world.getChunkAt(at)).thenReturn(chunk);
        when(world.spawn(eq(at), eq(Mannequin.class), org.mockito.ArgumentMatchers.<Consumer<? super Mannequin>>any())).thenReturn(body);
        when(body.getUniqueId()).thenReturn(UUID.randomUUID());
        when(body.getLocation()).thenReturn(at);
        when(body.getKiller()).thenReturn(killer);
        when(victim.getServer()).thenReturn(mock(Server.class));
        when(victim.getLocation()).thenReturn(at);
        when(victim.getWorld()).thenReturn(world);
        when(killer.getUniqueId()).thenReturn(attackerId);
        when(victim.getUniqueId()).thenReturn(victimId);
        when(game.number("protection.combat-seconds",0,31536000)).thenReturn(30);
        var config = new YamlConfiguration();
        config.set("protection.same-address", true);
        when(game.getConfig()).thenReturn(config);
        when(game.live()).thenReturn(true);
        when(game.playing(any())).thenReturn(true);
        when(game.now()).thenReturn(1000L);
        game.cap = 20;
        game.season = new Season();
        game.season.ends = 100000;
        game.season.join(attackerId,"Attacker",1,1000);
        game.season.join(victimId,"Victim",1,1000);
        when(game.member(killer)).thenReturn(game.season.members.get(attackerId));
        combat = new Combat(game);
    }

    private void depart(boolean tagged) {
        if (tagged) {
            var hit = mock(EntityDamageEvent.class);
            var source = mock(DamageSource.class);
            when(hit.getFinalDamage()).thenReturn(1D);
            when(hit.getEntity()).thenReturn(victim);
            when(hit.getDamageSource()).thenReturn(source);
            when(source.getCausingEntity()).thenReturn(killer);
            combat.tag(hit);
        }
        var quit = mock(PlayerQuitEvent.class);
        when(quit.getPlayer()).thenReturn(victim);
        combat.leave(quit);
    }

    @Test void bodyKillTransfersOnceAndUsesOfflineVictimHooks() {
        depart(true);
        var death = mock(EntityDeathEvent.class);
        when(death.getEntity()).thenReturn(body);
        combat.death(death);
        combat.death(death);
        assertThat(game.season.members.get(attackerId).hearts).isEqualTo(2);
        assertThat(game.season.members.get(victimId).hearts).isZero();
        verify(hooks).death(victimId, at);
        verify(hooks).kill(killer, victimId, at, true);
        verify(chunk).removePluginChunkTicket(game);
    }

    @Test void sharedAddressOnOfflineBodyDoesNotAwardHeartsOrEscrow() {
        var address = new java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 25565);
        when(killer.getAddress()).thenReturn(address);
        when(victim.getAddress()).thenReturn(address);
        game.season.bounties.put(victimId, 8);
        depart(true);
        var death = mock(EntityDeathEvent.class);
        when(death.getEntity()).thenReturn(body);
        combat.death(death);
        assertThat(game.season.members.get(attackerId).hearts).isOne();
        assertThat(game.season.bounties).containsEntry(victimId, 8);
        verify(hooks).death(victimId, at);
        verify(hooks, never()).kill(killer, victimId, at, true);
    }

    @Test void reconnectRestoresRemainingBodyHealthWithoutASecondDeath() {
        depart(true);
        when(body.getHealth()).thenReturn(1.25);
        when(victim.getHealth()).thenReturn(2D);
        combat.returned(victim);
        combat.returned(victim);
        verify(victim).setHealth(1.25);
        verify(body).remove();
        verify(chunk).removePluginChunkTicket(game);
        assertThat(game.season.members.get(victimId).hearts).isOne();
    }

    @Test void peacefulLogoutLeavesNoBody() {
        depart(false);
        verify(chunk, never()).addPluginChunkTicket(game);
    }
}
