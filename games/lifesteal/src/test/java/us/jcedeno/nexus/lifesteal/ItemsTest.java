package us.jcedeno.nexus.lifesteal;

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.block.Action;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.*;
import org.bukkit.plugin.ServicePriority;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.cosmetics.CosmeticHooks;
import us.jcedeno.nexus.testing.PaperExtension;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class ItemsTest {
    @RegisterExtension final PaperExtension paper = new PaperExtension();
    @Test void onlyTaggedRecipeOutputIsConsumedAndAnItemAtTheCapIsRetained() throws Exception {
        var game = mock(LifestealPlugin.class);
        when(game.namespace()).thenReturn("nexuslifesteal");
        try (var reader = new InputStreamReader(Objects.requireNonNull(getClass().getResourceAsStream("/config.yml")),
            StandardCharsets.UTF_8)) {
            when(game.getConfig()).thenReturn(YamlConfiguration.loadConfiguration(reader));
        }
        when(game.text(any(), anyString())).thenReturn(Component.text("Season item"));
        paper.enable(plugin -> {
            var api = mock(NexusApi.class);
            when(api.cosmetics()).thenReturn(CosmeticHooks.NONE);
            Bukkit.getServicesManager().register(NexusApi.class,api,plugin,ServicePriority.Normal);
        });
        var items = new Items(game);
        var recipe = (ShapedRecipe) Bukkit.getRecipe(new NamespacedKey(game, "heart"));
        assertThat(recipe.getShape()).containsExactly("DGD","GTG","DGD");
        var item = recipe.getResult().asQuantity(2);
        assertThat(items.marked(new ItemStack(item.getType()), "heart")).isFalse();
        var player = paper.server().addPlayer("Miner");
        var season = new Season();
        season.ends = 10000;
        var member = season.join(player.getUniqueId(), player.getName(), 1, 1000);
        game.season = season;
        game.escrow = mock(InventoryEscrow.class);
        game.cap = 2;
        when(game.playing(player)).thenReturn(true);
        when(game.member(player)).thenReturn(member);
        player.getInventory().setItemInMainHand(item);
        for (int clicks = 0; clicks < 2; clicks++) {
            var event = new PlayerInteractEvent(player, Action.RIGHT_CLICK_AIR, player.getInventory().getItemInMainHand(),
                null, org.bukkit.block.BlockFace.SELF, EquipmentSlot.HAND);
            items.interact(event);
        }
        assertThat(member.hearts).isEqualTo(2);
        assertThat(player.getInventory().getItemInMainHand().getAmount()).isOne();
        verify(game, times(1)).save();
    }
}
