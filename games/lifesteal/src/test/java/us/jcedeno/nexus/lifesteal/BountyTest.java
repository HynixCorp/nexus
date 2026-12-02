package us.jcedeno.nexus.lifesteal;

import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class BountyTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();

    @Test void commandEscrowsAcrossStacksAndCollectsOnlyWhatFits() {
        var sponsor = paper.server().addPlayer("Sponsor");
        var hunter = paper.server().addPlayer("Hunter");
        var target = paper.server().addPlayer("Target");
        var game = mock(LifestealPlugin.class);
        var config = new YamlConfiguration();
        config.set("bounties.max-on-target", 90);
        when(game.getConfig()).thenReturn(config);
        when(game.ready()).thenReturn(true);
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
        commands.run(sponsor, new String[]{"bounty","Target","10"});
        assertThat(season.bounties).containsEntry(target.getUniqueId(), 80);
        assertThat(sponsor.getInventory().containsAtLeast(new ItemStack(Material.DIAMOND), 4)).isTrue();
        assertThat(sponsor.getInventory().containsAtLeast(new ItemStack(Material.DIAMOND), 5)).isFalse();

        season.death(target.getUniqueId(), hunter.getUniqueId(), false, 150, 100, 20, 0);
        var hunterAccount = season.members.get(hunter.getUniqueId());
        for (int slot = 0; slot < hunter.getInventory().getSize(); slot++)
            hunter.getInventory().setItem(slot, new ItemStack(Material.STONE,64));
        hunter.getInventory().setItem(0, new ItemStack(Material.DIAMOND,60));
        commands.run(hunter, new String[]{"collect"});
        assertThat(hunterAccount.purse).isEqualTo(76);
        assertThat(hunter.getInventory().getItem(0).getAmount()).isEqualTo(64);
        commands.run(hunter, new String[]{"collect"});
        assertThat(hunterAccount.purse).isEqualTo(76);
        hunter.getInventory().clear();
        commands.run(hunter, new String[]{"collect"});
        commands.run(hunter, new String[]{"collect"});
        assertThat(hunterAccount.purse).isZero();
        assertThat(hunter.getInventory().containsAtLeast(new ItemStack(Material.DIAMOND),76)).isTrue();
    }
}
