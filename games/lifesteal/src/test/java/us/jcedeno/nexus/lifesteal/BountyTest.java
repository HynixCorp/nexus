package us.jcedeno.nexus.lifesteal;

import java.nio.file.Path;
import java.util.ArrayDeque;
import org.bukkit.Material;
import org.mockbukkit.mockbukkit.entity.PlayerMock;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BountyTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @TempDir Path data;

    @Test void commandEscrowsAcrossStacksAndCollectsOnlyWhatFits() {
        var sponsor = player("Sponsor");
        var hunter = player("Hunter");
        var target = paper.server().addPlayer("Target");
        var game = mock(LifestealPlugin.class);
        var config = new YamlConfiguration();
        config.set("bounties.max-on-target", 90);
        when(game.getConfig()).thenReturn(config);
        when(game.ready()).thenReturn(true);
        when(game.namespace()).thenReturn("nexuslifesteal");
        game.escrow = spy(new InventoryEscrow(game));
        doReturn(true).when(game.escrow).available(any());
        var commits = new ArrayDeque<Runnable>();
        doAnswer(call -> {
            commits.add(call.getArgument(0));
            return null;
        }).when(game).commitExchange(any());
        when(game.playing(any())).thenReturn(true);
        var season = new Season();
        season.ends = 90000;
        game.season = season;
        for (var p : java.util.List.of(sponsor, hunter, target)) {
            var member = season.join(p.getUniqueId(), p.getName(), 3, 100);
            when(game.member(p)).thenReturn(member);
        }
        var commands = new RealmCommands(game);
        sponsor.getInventory().setItem(0, new ItemStack(Material.DIAMOND, 64));
        sponsor.getInventory().setItem(1, new ItemStack(Material.DIAMOND, 20));
        commands.run(sponsor, new String[]{"bounty","Target","80"});
        assertThat(game.escrow.locked(sponsor)).isTrue();
        assertThat(sponsor.getInventory().getItem(0).getAmount()).isEqualTo(64);
        try (var disk = new SeasonStore(data.resolve("season.json"), ex -> fail("write failed", ex))) {
            season.id = "bounties";
            disk.checkpointForSnapshot(season).join();
            var restored = disk.open("bounties", 0, 90000).join();
            assertThat(restored.bounties).containsEntry(target.getUniqueId(), 80);
            var restarted = new InventoryEscrow(game);
            game.season = restored;
            restarted.recover(sponsor); // Player data still holds the pre-transaction slots.
            assertThat(sponsor.getInventory().getItem(1).getAmount()).isEqualTo(4);
            sponsor.getInventory().setItem(1, new ItemStack(Material.DIAMOND, 2));
            restarted.recover(sponsor); // Saved receipt prevents a second delivery.
            assertThat(sponsor.getInventory().getItem(1).getAmount()).isEqualTo(2);
            game.season = season;
        }
        commits.remove().run();
        commands.run(sponsor, new String[]{"bounty","Target","10"});
        assertThat(season.bounties).containsEntry(target.getUniqueId(), 80);
        assertThat(sponsor.getInventory().containsAtLeast(new ItemStack(Material.DIAMOND), 2)).isTrue();
        assertThat(sponsor.getInventory().containsAtLeast(new ItemStack(Material.DIAMOND), 3)).isFalse();

        season.death(target.getUniqueId(), hunter.getUniqueId(), false, 150, 100, 20, 0);
        var hunterAccount = season.members.get(hunter.getUniqueId());
        for (int slot = 0; slot < hunter.getInventory().getSize(); slot++)
            hunter.getInventory().setItem(slot, new ItemStack(Material.STONE,64));
        hunter.getInventory().setItem(0, new ItemStack(Material.DIAMOND,60));
        commands.run(hunter, new String[]{"collect"});
        assertThat(hunter.getInventory().getItem(0).getAmount()).isEqualTo(60);
        commits.remove().run();
        assertThat(hunterAccount.purse).isEqualTo(76);
        assertThat(hunter.getInventory().getItem(0).getAmount()).isEqualTo(64);
        commands.run(hunter, new String[]{"collect"});
        assertThat(hunterAccount.purse).isEqualTo(76);
        hunter.getInventory().clear();
        commands.run(hunter, new String[]{"collect"});
        commits.remove().run();
        commands.run(hunter, new String[]{"collect"});
        commits.remove().run();
        assertThat(hunterAccount.purse).isZero();
        assertThat(hunter.getInventory().containsAtLeast(new ItemStack(Material.DIAMOND),76)).isTrue();
    }

    private PlayerMock player(String name) {
        var player = new PlayerMock(paper.server(), name) {
            @Override public void saveData() { /* MockBukkit keeps the receipt in memory. */ }
        };
        paper.server().addPlayer(player);
        return player;
    }
}
