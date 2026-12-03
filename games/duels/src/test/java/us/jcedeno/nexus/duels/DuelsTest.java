package us.jcedeno.nexus.duels;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Arrow;
import org.bukkit.entity.Player;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.entity.FoodLevelChangeEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent;
import org.bukkit.event.entity.EntityRegainHealthEvent.RegainReason;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.assignment.MatchAssignments.Arrival;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.PaperExtension;

class DuelsTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private Duels game;
    private FakeNexusApi api;

    private void setup(int capacity) { setup(capacity, "ranked"); }

    private void setup(int capacity, String mode) {
        var lobby = paper.server().addSimpleWorld("lobby");
        var arenas = paper.server().addSimpleWorld("arenas");
        var context = new FakeNexusApi.Context("duels", ServerKind.SERVER_KIND_MINIGAME, 32, Optional.empty(),
            Map.of("game.mode", mode, "duels.arenas", Integer.toString(capacity), "duels.countdown-seconds", "1",
                "duels.round-break-seconds", "1", "duels.celebration-seconds", "1"));
        try (var source = DuelsTest.class.getResourceAsStream("/config.yml")) {
            var yaml = YamlConfiguration.loadConfiguration(new InputStreamReader(source, StandardCharsets.UTF_8));
            yaml.set("kit-defaults.best-of", 1);
            paper.enable(plugin -> {
                api = FakeNexusApi.install(plugin, context, false);
                game = new Duels(plugin, api, DuelRules.read(yaml, context), arenas, lobby.getSpawnLocation(),
                    Clock.fixed(Instant.parse("2026-12-02T12:00:00Z"), ZoneOffset.UTC), new HotbarLayouts.Memory());
                plugin.getServer().getPluginManager().registerEvents(new DuelEvents(game), plugin);
            });
        } catch (java.io.IOException ex) {
            throw new java.io.UncheckedIOException(ex);
        }
    }

    @Test void restoresOnlyDirtyBlocksBeforeReturningSlotToFreeList() {
        setup(2);
        var pool = game.arenas;
        var kit = game.rules.kits().get("uhc");
        var first = pool.reserve(kit);
        var other = pool.reserve(kit);
        assertThat(pool.reserve(kit)).isNull();
        for (int i = 0; i < 15; i++) pool.tick();
        assertThat(first.ready()).isTrue();
        var block = first.spawn(0, 0, 1).getBlock();
        first.place(block, block.getBlockData());
        block.setType(Material.OAK_PLANKS, false);
        first.remember(block, block.getBlockData());
        block.setType(Material.LAVA, false);
        var untouched = other.spawn(0, 0, 1).getBlock();
        untouched.setType(Material.OBSIDIAN, false);
        first.release();
        assertThat(pool.available()).isZero();
        pool.tick();
        assertThat(block.getType()).isEqualTo(Material.AIR);
        assertThat(untouched.getType()).isEqualTo(Material.OBSIDIAN);
        assertThat(pool.reserve(kit)).isSameAs(first);
    }

    @Test void enforcesKitRulesAndKeepsConcurrentArenasAndChatIsolated() {
        setup(2);
        var a = paper.server().addPlayer("Alpha");
        var b = paper.server().addPlayer("Bravo");
        var c = paper.server().addPlayer("Charlie");
        var d = paper.server().addPlayer("Delta");
        var spectator = paper.server().addPlayer("Echo");
        duel(a, b, "classic", 1);
        duel(c, d, "uhc", 1);
        advance(50);
        assertThat(game.match(a).phase).isEqualTo(DuelMatch.Phase.FIGHTING);
        assertThat(game.match(c).phase).isEqualTo(DuelMatch.Phase.FIGHTING);
        assertThat(game.hears(a, b)).isTrue();
        assertThat(game.hears(a, c)).isFalse();
        assertThat(game.match(a).arena.contains(c.getLocation())).isFalse();
        assertThat(game.match(a).opponents(a.getUniqueId(), c.getUniqueId())).isFalse();
        assertThat(a.canSee(c)).isFalse();
        game.spectate(spectator, a);
        assertThat(game.hears(a, spectator)).isTrue();
        assertThat(game.hears(c, spectator)).isFalse();
        assertThat(a.canSee(spectator)).isFalse();

        var events = new DuelEvents(game);
        var arrow = mock(Arrow.class);
        when(arrow.getUniqueId()).thenReturn(UUID.randomUUID());
        when(arrow.getLocation()).thenReturn(a.getLocation());
        game.projectile(a, arrow);
        var crossArenaImpact = new ProjectileHitEvent(arrow, c, null, null);
        events.impact(crossArenaImpact);
        assertThat(crossArenaImpact.isCancelled()).isTrue();
        var inArenaImpact = new ProjectileHitEvent(arrow, b, null, null);
        events.impact(inArenaImpact);
        assertThat(inArenaImpact.isCancelled()).isFalse();
        assertThat(game.match(a).scores.get(a.getUniqueId()).landed).isEqualTo(1);

        var noHunger = new FoodLevelChangeEvent(a, 17, null);
        events.hunger(noHunger);
        assertThat(noHunger.isCancelled()).isTrue();
        var hunger = new FoodLevelChangeEvent(c, 17, null);
        events.hunger(hunger);
        assertThat(hunger.isCancelled()).isFalse();
        var natural = new EntityRegainHealthEvent(c, 2, RegainReason.SATIATED);
        var potion = new EntityRegainHealthEvent(c, 2, RegainReason.MAGIC);
        events.regeneration(natural);
        events.regeneration(potion);
        assertThat(natural.isCancelled()).isTrue();
        assertThat(potion.isCancelled()).isFalse();
        var base = c.getLocation().clone().subtract(0, 1, 0).getBlock();
        var breaking = new BlockBreakEvent(base, c);
        events.breaking(breaking);
        assertThat(breaking.isCancelled()).isTrue();
        assertThat(game.rules.kits().get("uhc").allowsPlacement(Material.OAK_PLANKS)).isTrue();
        assertThat(game.rules.kits().get("classic").allowsPlacement(Material.OAK_PLANKS)).isFalse();
        assertThat(game.rules.kits().get("crystal").allowsPlacement(Material.RESPAWN_ANCHOR)).isTrue();
        assertThat(game.rules.kits().get("spear").loadout()[0].getType()).isEqualTo(Material.DIAMOND_SPEAR);
    }

    @Test void acceptsOnlyInviteeAndReportsBestOfWithClonedInventory() {
        setup(1);
        var a = paper.server().addPlayer("Alpha");
        var b = paper.server().addPlayer("Bravo");
        var outsider = paper.server().addPlayer("Charlie");
        game.challenge(a, b, game.rules.kits().get("potion"), 3);
        game.accept(outsider, a);
        assertThat(game.match(outsider)).isNull();
        game.accept(b, a);
        assertThat(game.match(a)).isSameAs(game.match(b));
        advance(50);
        var match = game.match(a);
        game.hit(match, a.getUniqueId(), b.getUniqueId());
        game.hit(match, a.getUniqueId(), b.getUniqueId());
        game.eliminate(b, a.getUniqueId());
        advance(50);
        assertThat(match.phase).isEqualTo(DuelMatch.Phase.FIGHTING);
        assertThat(api.status().results()).isEmpty();

        var item = ItemStack.of(Material.SPLASH_POTION);
        b.getInventory().setItem(5, item);
        game.eliminate(b, a.getUniqueId());
        advance(1);
        b.getInventory().setItem(5, ItemStack.of(Material.DIRT));
        var snapshot = match.snapshots.get(b.getUniqueId());
        assertThat(snapshot.health()).isZero();
        assertThat(snapshot.potions()).isGreaterThan(0);
        game.inventory(a, b.getName());
        assertThat(a.getOpenInventory().getTopInventory().getItem(5).getType()).isEqualTo(Material.SPLASH_POTION);
        var attempt = new InventoryClickEvent(a.getOpenInventory(), InventoryType.SlotType.CONTAINER, 5,
            ClickType.LEFT, InventoryAction.PICKUP_ALL);
        new DuelEvents(game).click(attempt);
        assertThat(attempt.isCancelled()).isTrue();
        game.inventory(outsider, b.getName());
        assertThat(outsider.getOpenInventory().getTopInventory()).isNull();
        var result = api.status().results().getFirst();
        assertThat(result.getMode()).isEqualTo("casual");
        assertThat(result.getWinnersList()).extracting(winner -> winner.getUuid()).containsExactly(a.getUniqueId().toString());
        assertThat(result.getStatsOrThrow(a.getUniqueId().toString()).getDeltasMap())
            .containsEntry("wins_potion", 1L).containsEntry("kills", 2L);
        assertThat(result.getStatsOrThrow(b.getUniqueId().toString()).getDeltasMap())
            .containsEntry("losses_potion", 1L).containsEntry("deaths", 2L);
    }

    @Test void pairsTwoFullyArrivedPartiesIntoRankedTeams() {
        setup(2);
        var a = paper.server().addPlayer("Alpha");
        var b = paper.server().addPlayer("Bravo");
        var c = paper.server().addPlayer("Charlie");
        var d = paper.server().addPlayer("Delta");
        var first = List.of(a.getUniqueId(), b.getUniqueId());
        var second = List.of(c.getUniqueId(), d.getUniqueId());
        game.arrive(new Arrival(first.getFirst(), "first", "ranked", first, 1));
        game.arrive(new Arrival(second.getFirst(), "second", "ranked", second, 2));
        game.arrive(new Arrival(second.getLast(), "second", "ranked", second, 3));
        advance(25);
        assertThat(game.match(a)).isNull();
        assertThat(game.match(c)).isNull();
        game.arrive(new Arrival(first.getLast(), "first", "ranked", first, 4));
        advance(60);
        var match = game.match(a);
        assertThat(match).isNotNull();
        assertThat(match.opponents(a.getUniqueId(), b.getUniqueId())).isFalse();
        assertThat(match.opponents(a.getUniqueId(), c.getUniqueId())).isTrue();
        game.eliminate(c, a.getUniqueId());
        game.eliminate(d, b.getUniqueId());
        advance(1);
        var report = api.status().results().getFirst();
        assertThat(report.getMode()).isEqualTo("ranked");
        assertThat(report.getParticipantsCount()).isEqualTo(4);
        assertThat(report.getWinnersList()).extracting(winner -> winner.getUuid())
            .containsExactlyInAnyOrder(a.getUniqueId().toString(), b.getUniqueId().toString());
    }

    @Test void fallAfterKnockbackCreditsTheAttackerEvenWhenTheVictimNeverHitBack() {
        setup(1);
        var attacker = paper.server().addPlayer("Attacker");
        var victim = paper.server().addPlayer("Victim");
        duel(attacker, victim, "classic", 1);
        advance(50);
        game.hit(game.match(attacker), attacker.getUniqueId(), victim.getUniqueId());
        game.eliminate(victim, null);
        advance(1);

        assertThat(api.status().results()).singleElement().satisfies(result ->
            assertThat(result.getStatsOrThrow(attacker.getUniqueId().toString()).getDeltasMap())
                .containsEntry("kills", 1L));
    }

    @Test void layoutSavesAnIsolatedPermutationAndDoesNotAlterKitContents() {
        setup(1);
        var player = paper.server().addPlayer("Editor");
        var stranger = UUID.randomUUID();
        var order = List.of(2, 1, 0, 3, 4, 5, 6, 7, 8);
        var classic = game.rules.kits().get("classic");
        game.layouts.save(player, classic.id(), 0, order);
        assertThat(game.layouts.rearrange(player.getUniqueId(), classic.id(), classic.loadout())[0].getType()).isEqualTo(Material.BOW);
        assertThat(game.layouts.rearrange(stranger, classic.id(), classic.loadout())[0].getType()).isEqualTo(Material.IRON_SWORD);
        assertThat(game.layouts.order(player.getUniqueId(), "bow")).startsWith(0, 1, 2);
    }

    @Test void laterLayoutChangesDoNotRearrangeTheNextRoundOfAnActiveDuel() {
        setup(1);
        var player = paper.server().addPlayer("Layout");
        var opponent = paper.server().addPlayer("Opponent");
        game.layouts.save(player, "classic", 0, List.of(2, 1, 0, 3, 4, 5, 6, 7, 8));

        duel(player, opponent, "classic", 3);
        advance(45);
        assertThat(player.getInventory().getItem(0).getType()).isEqualTo(Material.BOW);
        game.eliminate(opponent, player.getUniqueId());
        advance(1);
        assertThat(game.match(player).phase).isEqualTo(DuelMatch.Phase.BETWEEN);

        game.layouts.save(player, "classic", 0, HotbarLayouts.DEFAULT);
        advance(45);
        assertThat(game.match(player).phase).isEqualTo(DuelMatch.Phase.FIGHTING);
        assertThat(player.getInventory().getItem(0).getType()).isEqualTo(Material.BOW);
    }

    @Test void casualSeasonsRotateAndFridayMutatorsExcludeRankedMatches() {
        setup(1, "casual");
        assertThat(game.rules.featured(Instant.parse("2026-12-01T00:00:00Z")).id()).isEqualTo("mace");
        assertThat(game.rules.featured(Instant.parse("2026-12-08T00:00:00Z")).id()).isEqualTo("crystal");
        var friday = Instant.parse("2026-12-04T00:00:00Z");
        assertThat(game.rules.mutator(friday, false).gravity()).isLessThan(1);
        assertThat(game.rules.mutator(friday, true)).isEqualTo(DuelRules.Mutator.NONE);
    }

    private void duel(Player a, Player b, String kit, int rounds) {
        game.challenge(a, b, game.rules.kits().get(kit), rounds);
        game.accept(b, a);
    }

    private void advance(int ticks) { for (int i = 0; i < ticks; i++) game.tick(); }
}
