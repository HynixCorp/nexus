package us.jcedeno.nexus.lobby;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static us.jcedeno.nexus.proto.v1.BattlePassTrack.*;
import static us.jcedeno.nexus.proto.v1.EconomyCurrency.*;
import static us.jcedeno.nexus.proto.v1.ProgressionPeriod.*;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.client.NexusRpcException;
import us.jcedeno.nexus.proto.v1.*;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.PaperExtension;

class LobbyStorefrontTest {
    @RegisterExtension
    final PaperExtension paper = new PaperExtension();

    @TempDir Path folder;

    @Test void buildsTheSelectorFromConfigurationAndKeepsShippedDefaultsForExistingInstalls() throws Exception {
        Files.writeString(folder.resolve("menus.yml"), """
            games:
              uhc:
                name: Chronicle UHC
              bedwars:
                enabled: false
              bridge:
                icon: invalid_icon
            """);
        LobbyPlugin plugin = fakeLobby();
        assertThat(plugin.ui.games()).extracting(LobbyUi.Game::id).contains("uhc", "duels", "arcade").doesNotContain("bedwars");
        assertThat(plugin.ui.gameName("uhc")).isEqualTo("Chronicle UHC");
        var bridge = plugin.ui.games().stream().filter(game -> game.id().equals("bridge")).findFirst().orElseThrow();
        assertThat(bridge.icon()).isEqualTo(Material.COMPASS);
        assertThat(bridge.modes()).containsExactly("solo", "doubles", "fours", "solo-ranked", "doubles-ranked", "fours-ranked");
        assertThat(bridge.rankedModes()).containsExactly("solo-ranked", "doubles-ranked", "fours-ranked");
        var config = resource("config.yml");
        assertThat(config.getConfigurationSection("npcs").getKeys(false)).containsAll(
            plugin.ui.games().stream().map(LobbyUi.Game::id).toList());
    }

    @Test void confirmsTheExactOfferAndRetryReturnsTheOriginalReceipt() {
        var backend = new StoreBackend.Standalone();
        String player = UUID.randomUUID().toString();
        var product = backend.catalog().join().getProducts(0);
        var purchase = StorePurchase.quote(player, product, ECONOMY_CURRENCY_COINS);
        assertThat(purchase.request().getExpectedProduct()).isEqualTo(product);
        assertThat(purchase.request().getIdempotencyKey()).isNotBlank();
        assertThat(backend.wallet(player).join().getCoins()).isEqualTo(500);

        var stale = StorePurchase.quote(player, product.toBuilder().setPrice(product.getPrice().toBuilder().setCoins(99)).build(),
            ECONOMY_CURRENCY_COINS);
        assertThatThrownBy(() -> stale.submit(backend).join()).hasCauseInstanceOf(NexusRpcException.class)
            .hasRootCauseMessage(StorePurchase.STALE_QUOTE);
        assertThat(backend.wallet(player).join().getCoins()).isEqualTo(500);

        var paid = purchase.submit(backend).join();
        assertThat(paid.getPurchase().getAmount()).isEqualTo(100);
        assertThat(paid.getWallet().getCoins()).isEqualTo(400);
        assertThat(purchase.submit(backend).join()).isEqualTo(paid);
        assertThat(backend.wallet(player).join().getCoins()).isEqualTo(400);
        assertThat(StoreMenus.productUrl("https://nexus.example", "spark-trail"))
            .isEqualTo("https://nexus.example/store/product/spark-trail");
        assertThat(StoreMenus.productUrl("http://nexus.example", "spark-trail")).isEmpty();
        assertThat(StoreMenus.productUrl("https://nexus.example", "../wallet")).isEmpty();
    }

    @Test void rendersQuestAndPassStatesAndUpdatesTheWalletForClaimedRewards() throws Exception {
        LobbyPlugin plugin = fakeLobby();
        var economy = new StoreBackend.Standalone();
        var backend = new ProgressionBackend.Standalone(economy);
        var player = paper.server().addPlayer();
        String id = LobbyPlayers.id(player);
        var menus = new ProgressionMenus(plugin, backend);
        var quests = backend.quests(id).join();
        var daily = quests.get(0);
        assertThat(daily.getPeriod()).isEqualTo(PROGRESSION_PERIOD_DAILY);
        assertThat(quests.get(1).getPeriod()).isEqualTo(PROGRESSION_PERIOD_WEEKLY);
        assertThat(plain(menus.questLore(player, daily, Instant.now()))).contains("25 coins", "Click to claim");
        assertThat(plain(menus.questLore(player, daily, Instant.now().plus(Duration.ofDays(3))))).contains("Expired");
        backend.claimQuest(id, daily.getId()).join();
        backend.claimQuest(id, daily.getId()).join();
        assertThat(plain(menus.questLore(player, backend.quests(id).join().getFirst(), Instant.now()))).contains("Claimed");
        assertThat(economy.wallet(id).join().getCoins()).isEqualTo(525);

        var pass = backend.pass(id).join();
        var tier = pass.getTiers(0);
        assertThat(plain(menus.tierLore(player, pass, tier, BATTLE_PASS_TRACK_FREE))).contains("25 coins", "Click to claim");
        assertThat(plain(menus.tierLore(player, pass, tier, BATTLE_PASS_TRACK_PREMIUM))).contains("Premium pass required");
        var product = economy.catalog().join().getProducts(1);
        StorePurchase.quote(id, product, ECONOMY_CURRENCY_GEMS).submit(economy).join();
        pass = backend.pass(id).join();
        assertThat(plain(menus.tierLore(player, pass, tier, BATTLE_PASS_TRACK_PREMIUM))).contains("Click to claim");
        backend.claimTier(id, pass.getSeason().getId(), tier.getTier(), BATTLE_PASS_TRACK_PREMIUM).join();
        pass = backend.pass(id).join();
        assertThat(plain(menus.tierLore(player, pass, pass.getTiers(0), BATTLE_PASS_TRACK_PREMIUM))).contains("Claimed");
    }

    @Test void profileActionsAndHostingToolsHaveLocalizedHelp() throws Exception {
        for (String locale : List.of("en_US", "es_ES", "de_DE", "fr_FR", "pt_BR")) {
            var lang = resource("lang/" + locale + ".yml");
            for (String action : List.of("profile.store", "profile.quests", "profile.pass", "profile.daily",
                "profile.social", "profile.parkour", "server.hosting-tools")) {
                assertThat(lang.getString("lobby.help." + action)).as("%s %s", locale, action).isNotBlank();
            }
        }
    }

    @Test void rendersLeaderboardWithRankedRowsOrAnEmptyState() throws Exception {
        var config = resource("config.yml");
        var board = LobbyDisplays.request(config.getConfigurationSection("leaderboards.uhc-wins.rotation.bedwars"));
        assertThat(board.getGameType()).isEqualTo("bedwars");
        assertThat(board.getPeriod()).isEqualTo(PROGRESSION_PERIOD_WEEKLY);
        var entries = new ProgressionBackend.Standalone(new StoreBackend.Standalone()).leaderboard(board).join().getEntriesList();
        Component heading = Component.text("BedWars Wins (Weekly)");
        Component empty = Component.text("No scores");
        assertThat(plain(List.of(LobbyDisplays.renderRanking(heading, entries, empty,
            entry -> Component.text("#" + entry.getRank() + " " + entry.getPlayer().getName() + " · " + entry.getValue())))))
            .containsExactly("BedWars Wins (Weekly)\n#1 MossyPlayer · 12");
        assertThat(plain(List.of(LobbyDisplays.renderRanking(heading, List.of(), empty, entry -> Component.empty()))))
            .containsExactly("BedWars Wins (Weekly)\nNo scores");
    }

    @Test void configuresTheParkourLeaderboardForTheShippedCourse() throws Exception {
        var config = resource("config.yml");
        var request = LobbyDisplays.request(config.getConfigurationSection("leaderboards.uhc-wins.rotation.parkour"));
        assertThat(request.getGameType()).isEqualTo("parkour");
        assertThat(request.getStatKey()).isEqualTo("best_time_ms");
        assertThat(request.getMode()).isEqualTo(config.getString("parkour.id"));
        assertThat(request.getPeriod()).isEqualTo(PROGRESSION_PERIOD_ALL_TIME);
        var backend = new ProgressionBackend.Standalone(new StoreBackend.Standalone());
        assertThat(backend.leaderboard(request).join().getEntriesList()).isEmpty();
        assertThat(resource("lang/en_US.yml").getString("lobby.progress.parkour-ranking")).contains("<course>", "<period>");
    }

    @Test void enforcesCheckpointOrderAndMeasuresElapsedTime() {
        var run = new ParkourRun(1000, 3);
        assertThat(run.reach(2)).isFalse();
        assertThat(run.reach(1)).isTrue();
        assertThat(run.reach(1)).isFalse();
        assertThat(run.checkpoint()).isEqualTo(1);
        assertThat(run.reach(2)).isTrue();
        assertThat(run.finished()).isFalse();
        assertThat(run.reach(3)).isTrue();
        assertThat(run.finished()).isTrue();
        assertThat(run.elapsed(1_234_001_000L)).isEqualTo(Duration.ofMillis(1234));
        assertThat(LobbyParkour.format(run.elapsed(1_234_001_000L).toMillis())).isEqualTo("1.234");
        assertThat(LobbyPreferences.parseRecord("1234")).isEqualTo(1234L);
        assertThat(LobbyPreferences.parseRecord("-1")).isNull();
        assertThat(LobbyPreferences.parseRecord("9999999999999999999")).isNull();
    }

    private LobbyPlugin fakeLobby() {
        var plugin = mock(LobbyPlugin.class);
        when(plugin.getDataFolder()).thenReturn(folder.toFile());
        when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        when(plugin.getResource("menus.yml")).thenAnswer(ignored -> getClass().getResourceAsStream("/menus.yml"));
        when(plugin.getResource("lang/en_US.yml")).thenAnswer(ignored -> getClass().getResourceAsStream("/lang/en_US.yml"));
        paper.enable(owner -> {
            var context = new FakeNexusApi.Context("lobby", ServerKind.SERVER_KIND_LOBBY, 100, Optional.empty(), Map.of());
            plugin.api = FakeNexusApi.install(owner, context, true);
        });
        plugin.api.messages().registerBundle(plugin);
        plugin.ui = new LobbyUi(plugin, plugin.api);
        return plugin;
    }

    private YamlConfiguration resource(String name) throws Exception {
        try (var reader = new InputStreamReader(getClass().getResourceAsStream("/" + name), StandardCharsets.UTF_8)) {
            return YamlConfiguration.loadConfiguration(reader);
        }
    }

    private static List<String> plain(List<Component> parts) {
        return parts.stream().map(PlainTextComponentSerializer.plainText()::serialize).toList();
    }
}
