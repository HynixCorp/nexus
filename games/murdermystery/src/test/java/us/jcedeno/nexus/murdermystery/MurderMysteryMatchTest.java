package us.jcedeno.nexus.murdermystery;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.damage.DamageSource;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.AbstractArrow;
import org.bukkit.entity.ItemDisplay;
import org.bukkit.entity.Player;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityShootBowEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.mockbukkit.mockbukkit.scheduler.ScheduledTask;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.murdermystery.MatchItems.Kind;
import us.jcedeno.nexus.murdermystery.RoleDraft.Role;
import us.jcedeno.nexus.proto.v1.GameState;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyFloat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MurderMysteryMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private final List<Rendered> displays = new ArrayList<>();
    private record Rendered(Location at, ItemStack item, ItemDisplay display) {}

    private FakeNexusApi core;
    private MatchDriver driver;
    private MurderMysteryMatch match;
    private List<PlayerMock> players;

    @Test
    void detectiveBowDropsOnAKnifeKillAndTheInnocentUsesItToWin() throws Exception {
        start();
        var roles = roles();
        var murderer = roles.get(Role.MURDERER);
        var detective = roles.get(Role.DETECTIVE);
        var innocent = roles.get(Role.INNOCENT);
        attack(murderer, detective);
        assertThat(detective.getGameMode()).isEqualTo(GameMode.SPECTATOR);
        var marker = displays.stream().filter(display -> display.item().getType() == Material.BOW).findFirst().orElseThrow();
        innocent.teleport(marker.at().clone().subtract(0, 0.35, 0));
        driver.tick(5);
        assertThat(innocent.getInventory().getItem(Kind.BOW.slot).getType()).isEqualTo(Material.BOW);
        verify(marker.display()).remove();

        var shot = shoot(innocent);
        innocent.getInventory().setItem(Kind.ARROW.slot, null); // Paper normally consumes the ammo before the event.
        driver.tick(1);
        assertThat(innocent.getInventory().getItem(Kind.ARROW.slot).getType()).isEqualTo(Material.ARROW);
        new ProjectileHitEvent(shot, murderer, null, null).callEvent();
        driver.expectState(GameState.GAME_STATE_ENDING);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersList()).extracting(ref -> ref.getUuid()).containsExactlyInAnyOrder(id(innocent), id(detective));
            assertThat(result.getStatsOrThrow(id(murderer)).getDeltasMap()).containsEntry("games_played", 1L)
                .containsEntry("kills", 1L).containsEntry("kills_as_murderer", 1L).containsEntry("deaths", 1L);
            assertThat(result.getStatsOrThrow(id(innocent)).getDeltasMap()).containsEntry("wins", 1L)
                .containsEntry("wins_as_innocent", 1L).containsEntry("bow_kills", 1L);
            assertThat(result.getStatsOrThrow(id(detective)).getDeltasMap()).containsEntry("wins_as_detective", 1L);
        });
        assertThat(core.status().shutdowns()).containsExactly(new FakeNexusApi.Shutdown("match ended", Duration.ofSeconds(15)));
    }

    @Test
    void goldPickupsBuyOneShotAndShootingTheDetectiveEliminatesBothLawPlayers() throws Exception {
        start();
        var roles = roles();
        var innocent = roles.get(Role.INNOCENT);
        var detective = roles.get(Role.DETECTIVE);
        var coins = displays.stream().filter(display -> display.item().getType() == Material.GOLD_INGOT).limit(2).toList();
        assertThat(coins).hasSize(2);
        for (var coin : coins) {
            innocent.teleport(coin.at().clone().subtract(0, 0.35, 0));
            driver.tick(5);
            verify(coin.display()).remove();
        }
        var shot = shoot(innocent);
        assertThat(innocent.getInventory().getItem(Kind.BOW.slot)).isNull();
        new ProjectileHitEvent(shot, detective, null, null).callEvent();
        driver.expectState(GameState.GAME_STATE_ENDING);
        assertThat(detective.getGameMode()).isEqualTo(GameMode.SPECTATOR);
        assertThat(innocent.getGameMode()).isEqualTo(GameMode.SPECTATOR);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getStatsOrThrow(id(innocent)).getDeltasMap()).containsEntry("gold_collected", 2L)
                .containsEntry("deaths", 1L).doesNotContainKeys("kills", "bow_kills");
            assertThat(result.getStatsOrThrow(id(roles.get(Role.MURDERER))).getDeltasMap()).containsEntry("wins_as_murderer", 1L);
        });
    }

    @Test
    void privateMatchWaitsForItsOwnerAndLetsTheOwnerCancelTheCountdown() throws Exception {
        UUID ownerId = UUID.randomUUID();
        prepare(ServerKind.SERVER_KIND_CUSTOM_GAME, Optional.of(ownerId.toString()), Map.of());
        var owner = new PlayerMock(paper.server(), "Host", ownerId);
        paper.server().addPlayer(owner);
        var visitor = driver.join("Birch");
        assertThat(match.hostStart(owner)).isZero();
        driver.join("Cedar");
        runPlanner();
        driver.tick(100);
        driver.expectState(GameState.GAME_STATE_WAITING);
        assertThat(match.hostStart(visitor)).isZero();
        assertThat(match.hostStart(owner)).isOne();
        driver.awaitPhase("countdown", 5);
        assertThat(match.hostCancel(visitor)).isZero();
        assertThat(match.hostCancel(owner)).isOne();
        driver.expectState(GameState.GAME_STATE_WAITING);
        assertThat(match.hostStart(owner)).isOne();
        driver.awaitPhase("playing", 25);
    }

    @Test
    void infectionConversionsReplaceTheRealKitAndReportTheWholeInfectedSide() throws Exception {
        prepare(ServerKind.SERVER_KIND_MINIGAME, Optional.empty(), Map.of("game.mode", "infection",
            "murdermystery.infection.spawn-protection-seconds", "0"));
        players = List.of(driver.join("Aster"), driver.join("Birch"), driver.join("Cedar"));
        runPlanner();
        driver.awaitPhase("playing", 100);
        var infected = players.stream().filter(player -> match.role(player) == Role.INFECTED).findFirst().orElseThrow();
        var survivors = players.stream().filter(player -> match.role(player) == Role.SURVIVOR).toList();
        var converted = survivors.getFirst();
        attack(infected, converted);
        assertThat(converted.getGameMode()).isEqualTo(GameMode.ADVENTURE);
        assertThat(converted.getInventory().getItem(Kind.BOW.slot)).isNull();
        assertThat(converted.getInventory().getItem(Kind.KNIFE.slot).getType()).isEqualTo(Material.IRON_SWORD);
        attack(converted, survivors.getLast());
        driver.expectState(GameState.GAME_STATE_ENDING);
        assertThat(core.status().results()).singleElement().satisfies(result -> {
            assertThat(result.getWinnersCount()).isEqualTo(3);
            assertThat(result.getStatsOrThrow(id(converted)).getDeltasMap()).containsEntry("infection_times_converted", 1L)
                .containsEntry("infection_conversions", 1L).containsEntry("infection_wins_as_infected", 1L)
                .containsEntry("infection_deaths", 1L).containsEntry("kills", 1L);
        });
    }

    @SuppressWarnings("removal") // Simulate a plain, noncritical attack with Paper's damage event.
    private void attack(Player murderer, Player victim) {
        murderer.getInventory().setHeldItemSlot(Kind.KNIFE.slot);
        var damage = new EntityDamageByEntityEvent(murderer, victim, DamageCause.ENTITY_ATTACK,
            DamageSource.builder(DamageType.PLAYER_ATTACK).withCausingEntity(murderer).build(), 1);
        damage.callEvent();
        assertThat(damage.isCancelled()).isTrue();
    }

    private AbstractArrow shoot(Player player) {
        var shot = mock(AbstractArrow.class);
        when(shot.getUniqueId()).thenReturn(UUID.randomUUID());
        when(shot.isValid()).thenReturn(true);
        var inventory = player.getInventory();
        var event = new EntityShootBowEvent(player, inventory.getItem(Kind.BOW.slot), inventory.getItem(Kind.ARROW.slot),
            shot, EquipmentSlot.HAND, 1, true);
        event.callEvent();
        assertThat(event.isCancelled()).isFalse();
        return shot;
    }

    private Map<Role, Player> roles() {
        return players.stream().collect(Collectors.toMap(match::role, Function.identity()));
    }

    private String id(Player player) {
        return player.getUniqueId().toString();
    }

    private void start() throws Exception {
        prepare(ServerKind.SERVER_KIND_MINIGAME, Optional.empty(), Map.of());
        players = List.of(driver.join("Aster"), driver.join("Birch"), driver.join("Cedar"));
        runPlanner();
        driver.awaitPhase("playing", 100);
    }

    private void prepare(ServerKind kind, Optional<String> owner, Map<String, String> modeOverrides) {
        paper.server().addSimpleWorld("lobby");
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var overrides = new java.util.HashMap<>(modeOverrides);
            overrides.put("murdermystery.countdown-seconds", "1");
            overrides.put("murdermystery.gold.cost", "2");
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("murdermystery", kind, 3, owner, overrides), false);
            var settings = MatchSettings.load(config, core.context());
            var props = mock(MansionProps.class);
            when(props.display(any(), any(), anyFloat(), anyBoolean())).thenAnswer(call -> {
                var display = mock(ItemDisplay.class);
                displays.add(new Rendered(call.getArgument(0), call.getArgument(1), display));
                return display;
            });
            var game = GameBootstrap.start(plugin, new GameDefinition("murdermystery", "Murder Mystery",
                3, 3, Mode.ids()), session -> {
                var arena = new MansionArena(plugin, settings.mansion());
                match = new MurderMysteryMatch(plugin, core, session, settings, arena, props);
                paper.server().getPluginManager().registerEvents(new MatchEvents(match), plugin);
                return match.waiting();
            });
            driver = new MatchDriver(paper.server(), game);
        });
    }

    private void runPlanner() throws Exception {
        var planner = paper.server().getScheduler().getPendingTasks().stream().filter(task -> !task.isSync())
            .map(ScheduledTask.class::cast).findFirst().orElseThrow();
        planner.cancel();
        CompletableFuture.runAsync(planner.getRunnable()).get(5, TimeUnit.SECONDS);
    }
}
