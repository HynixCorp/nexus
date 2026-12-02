package us.jcedeno.nexus.cosmetics;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockbukkit.mockbukkit.entity.SnowballMock;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.cosmetics.Catalog.Slot;
import us.jcedeno.nexus.cosmetics.OwnershipProvider.Snapshot;
import us.jcedeno.nexus.proto.v1.EconomyEntitlements;
import us.jcedeno.nexus.testing.PaperExtension;

class EffectsTest {
    @RegisterExtension static final PaperExtension PAPER = new PaperExtension();
    private final List<Particle> played = new ArrayList<>();
    private final List<UUID> sources = new ArrayList<>();
    private final AtomicLong time = new AtomicLong();
    private final AtomicBoolean lobby = new AtomicBoolean();
    private Catalog catalog;
    private Settings settings;
    private Player player;
    private Player other;
    private Loadouts cache;
    private Effects effects;
    private Snapshot snapshot;

    @BeforeEach
    void setup() {
        catalog = Catalog.load(CatalogTest.yaml());
        var config = new YamlConfiguration();
        config.set("performance.projectiles-per-player", 1);
        settings = Settings.read(config, null);
        var home = PAPER.server().addSimpleWorld("lobby");
        player = PAPER.server().addPlayer("PlayerOne");
        other = PAPER.server().addPlayer("PlayerTwo");
        player.teleport(new Location(home, 1, 69, 2));
        other.teleport(new Location(home, 2, 69, 2));
        cache = new Loadouts(new OwnershipProvider() {
            @Override public CompletableFuture<Snapshot> read(UUID id) {
                return CompletableFuture.completedFuture(snapshot);
            }

            @Override public CompletableFuture<Void> change(UUID id, Catalog.Item item, boolean equip) {
                throw new AssertionError("Unexpected loadout mutation");
            }
        }, Runnable::run, Runnable::run, failure -> { throw new AssertionError(failure); });
        effects = new Effects(settings, catalog, cache, (source, owner, at, effect, personal, sound) -> {
            sources.add(source);
            return played.add(effect.particle());
        }, lobby::get, () -> true, time::get);
    }

    @Test
    void serviceDispatchRequiresOwnedAndEquippedForMatchingSlot() {
        PAPER.enable(plugin -> PAPER.server().getServicesManager()
            .register(CosmeticHooks.class, effects, plugin, ServicePriority.Normal));
        var hooks = CosmeticHooks.get();
        assertThat(hooks).isSameAs(effects);

        Location at = other.getLocation();
        var playerHealth = other.getHealth();
        var otherVelocity = other.getVelocity();
        snapshot = new Snapshot(Set.of("sea-glass", "snowfall"), Map.of("kill_effect", "ember-burst", "cage", "snowfall"),
            EconomyEntitlements.getDefaultInstance());
        cache.join(player.getUniqueId());
        hooks.kill(player, other, at, true);
        assertThat(played).isEmpty();
        assertThat(hooks.cageBlock(player).getMaterial()).isEqualTo(Material.GLASS);

        snapshot = new Snapshot(Set.of("sea-glass", "ember-burst", "snowfall"),
            Map.of("cage", "sea-glass", "kill_effect", "ember-burst", "death_effect", "snowfall"),
            EconomyEntitlements.getDefaultInstance());
        cache.refresh(player.getUniqueId(), true);
        hooks.kill(player, other, at, true);
        hooks.death(player, at);
        hooks.objective(player, at, "bed");
        hooks.objective(player, at, "goal");
        hooks.objective(player, at, "wool");
        assertThat(played).containsExactly(Particle.FLAME, Particle.SNOWFLAKE, Particle.FLAME, Particle.FLAME, Particle.FLAME);
        assertThat(hooks.cageBlock(player).getMaterial()).isEqualTo(Material.CYAN_STAINED_GLASS);
        assertThat(other.getLocation()).isEqualTo(at);
        assertThat(other.getHealth()).isEqualTo(playerHealth);
        assertThat(other.getVelocity()).isEqualTo(otherVelocity);
    }

    @Test
    void disconnectedVictimUsesTheCachedDeathEffectOnceAndTheKillUsesTheKillerLoadout() {
        equip("ember-burst");
        snapshot = new Snapshot(Set.of("snowfall"), Map.of("death_effect", "snowfall"),
            EconomyEntitlements.getDefaultInstance());
        UUID victim = other.getUniqueId();
        cache.join(victim);
        effects.quit(victim);
        cache.quit(victim);
        Location at = other.getLocation();
        CosmeticHooks.NONE.death(victim, at);
        CosmeticHooks.NONE.kill(player, victim, at, true);
        assertThat(played).isEmpty();

        effects.death(victim, at);
        effects.kill(player, victim, at, true);
        effects.death(victim, at);
        assertThat(played).containsExactly(Particle.SNOWFLAKE, Particle.FLAME);
        assertThat(sources).containsExactly(victim, player.getUniqueId());
    }

    @Test
    void victoryFramesStopAtTheRequestedDuration() {
        equip("firework-sparks");
        effects.victory(List.of(player), Duration.ofSeconds(1));
        assertThat(played).containsExactly(Particle.FIREWORK);
        time.set(Duration.ofMillis(500).toNanos());
        effects.tick(settings.victoryTicks());
        assertThat(played).hasSize(2);
        time.set(Duration.ofSeconds(1).toNanos());
        effects.tick(settings.victoryTicks() * 2);
        effects.tick(settings.victoryTicks() * 3);
        assertThat(played).hasSize(2);
    }

    @Test
    void invalidProjectilesStopAndFreeTheirTrackingSlot() {
        equip("flint-flicker");
        var projectile = new SnowballMock(PAPER.server(), UUID.randomUUID());
        projectile.setLocation(player.getLocation().clone().add(1, 1, 0));
        effects.projectile(player, projectile);
        effects.tick(settings.frameTicks());
        assertThat(played).containsExactly(Particle.SMALL_FLAME);
        projectile.remove();
        effects.tick(settings.frameTicks() * 2);
        assertThat(played).containsExactly(Particle.SMALL_FLAME);
        var next = new SnowballMock(PAPER.server(), UUID.randomUUID());
        next.setLocation(player.getLocation().clone().add(2, 1, 0));
        effects.projectile(player, next);
        effects.tick(settings.frameTicks() * 3);
        assertThat(played).containsExactly(Particle.SMALL_FLAME, Particle.SMALL_FLAME);
    }

    @Test
    void gadgetsRequireALobbyAndApplyCooldownWithoutMovement() {
        equip("pocket-snow");
        var at = player.getLocation();
        assertThat(effects.activate(player, Slot.GADGET, 100)).isEqualTo(Effects.Activation.LOBBY_ONLY);
        lobby.set(true);
        assertThat(effects.activate(player, Slot.GADGET, 100)).isEqualTo(Effects.Activation.PLAYED);
        assertThat(effects.activate(player, Slot.GADGET, 149)).isEqualTo(Effects.Activation.COOLDOWN);
        assertThat(effects.activate(player, Slot.GADGET, 150)).isEqualTo(Effects.Activation.PLAYED);
        assertThat(played).containsExactly(Particle.SNOWFLAKE, Particle.SNOWFLAKE);
        assertThat(player.getLocation()).isEqualTo(at);
    }

    private void equip(String id) {
        var item = catalog.find(id);
        snapshot = new Snapshot(Set.of(id), Map.of(item.slot().id(), id), EconomyEntitlements.getDefaultInstance());
        cache.join(player.getUniqueId());
    }
}
