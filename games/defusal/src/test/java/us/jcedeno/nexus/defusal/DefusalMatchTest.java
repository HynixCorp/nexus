package us.jcedeno.nexus.defusal;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.Optional;
import org.bukkit.Material;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.game.GameBootstrap;
import us.jcedeno.nexus.game.GameDefinition;
import us.jcedeno.nexus.proto.v1.PlayerRef;
import us.jcedeno.nexus.proto.v1.ServerKind;
import us.jcedeno.nexus.testing.FakeNexusApi;
import us.jcedeno.nexus.testing.MatchDriver;
import us.jcedeno.nexus.testing.PaperExtension;

class DefusalMatchTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    private DefusalMatch match;
    private MatchDriver driver;
    private FakeNexusApi core;

    @Test void privateMatchStartsOnHostRequestAndReportsTheRoundWinner() {
        var lobby = paper.server().addSimpleWorld("lobby").getSpawnLocation();
        paper.enable(plugin -> {
            var config = MatchDriver.yaml(getClass(), "config.yml");
            plugin.getConfig().addDefaults(config);
            var overrides = Map.of("game.countdown-seconds", "0", "defusal.buy-seconds", "1",
                "defusal.round-seconds", "1", "defusal.wins-needed", "1");
            core = FakeNexusApi.install(plugin, new FakeNexusApi.Context("defusal",
                ServerKind.SERVER_KIND_CUSTOM_GAME, 2, Optional.empty(), overrides), false);
            var rules = DefusalRules.load(config, overrides, 2, true);
            var arena = new Breakwater(plugin);
            var game = GameBootstrap.start(plugin, new GameDefinition("defusal", "Defusal", 2, 2, java.util.List.of("classic")),
                Map.of("classic", "teams-1"), session -> {
                    match = new DefusalMatch(session, core, rules, arena, lobby);
                    return match.waiting();
                });
            driver = new MatchDriver(paper.server(), game);
        });
        var attacker = driver.join("Aster");
        var defender = driver.join("Birch");
        defender.addAttachment(driver.session().plugin(), "nexus.defusal.host", true);
        driver.tick(20);
        match.start(attacker);
        driver.tick(2);
        assertThat(driver.session().currentPhase().id()).isEqualTo("waiting");

        match.start(defender);
        driver.awaitPhase("defusal", 20);
        match.buy(defender, "kit");
        assertThat(defender.getInventory().getItem(6).getType()).isEqualTo(Material.SHEARS);
        assertThat(attacker.getInventory().getItem(7).getType()).isEqualTo(Material.RESPAWN_ANCHOR);
        driver.awaitPhase("ending", 50);
        var result = core.status().results().getFirst();
        assertThat(result.getWinnersList()).extracting(PlayerRef::getName).containsExactly("Birch");
        assertThat(result.getStatsOrThrow(attacker.getUniqueId().toString()).getDeltasMap())
            .containsEntry("games_played", 1L).containsEntry("losses", 1L);
        assertThat(result.getStatsOrThrow(defender.getUniqueId().toString()).getDeltasMap())
            .containsEntry("games_played", 1L).containsEntry("rounds_won", 1L).containsEntry("wins", 1L);
    }
}
