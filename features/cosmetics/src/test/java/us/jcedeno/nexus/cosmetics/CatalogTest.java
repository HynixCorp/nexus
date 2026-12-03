package us.jcedeno.nexus.cosmetics;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import us.jcedeno.nexus.testing.PaperExtension;

class CatalogTest {
    @RegisterExtension static final PaperExtension PAPER = new PaperExtension();

    @Test
    void catalogMatchesEveryPublishedProduct() throws Exception {
        var catalog = Catalog.load(yaml());
        assertThat(catalog.ids()).hasSize(66);
        for (var slot : Catalog.Slot.values()) assertThat(catalog.in(slot)).hasSize(6);
        var seen = new HashSet<String>();
        try (var reader = resource("/economy-products.json")) {
            for (var entry : JsonParser.parseReader(reader).getAsJsonArray()) {
                var product = entry.getAsJsonObject();
                var id = product.get("id").getAsString();
                assertThat(seen.add(id)).isTrue();
                var item = catalog.find(id);
                assertThat(item).isNotNull();
                assertThat(product.get("displayName").getAsString()).isEqualTo(item.name());
                assertThat(product.get("slot").getAsString()).isEqualTo(item.slot().id());
                assertThat(product.get("rarity").getAsString()).isEqualTo("ECONOMY_RARITY_" + item.rarity());
                assertThat(product.get("kind").getAsString()).isEqualTo("ECONOMY_PRODUCT_KIND_COSMETIC");
                var price = product.getAsJsonObject("price");
                assertThat(price.get("coins").getAsLong()).isEqualTo(item.coins());
                assertThat(price.get("gems").getAsLong()).isEqualTo(item.gems());
            }
        }
        assertThat(seen).containsExactlyInAnyOrderElementsOf(catalog.ids());
    }

    @Test
    void cagesAllowOnlyFullStandardGlassVariants() {
        assertThat(Catalog.safeCage(Material.GLASS)).isTrue();
        assertThat(Catalog.safeCage(Material.RED_STAINED_GLASS)).isTrue();
        for (Material unsafe : new Material[] {Material.GLASS_PANE, Material.TINTED_GLASS, Material.SLIME_BLOCK,
            Material.RED_STAINED_GLASS_PANE, Material.SAND, Material.BARREL, Material.POWDER_SNOW, Material.FURNACE}) {
            assertThat(Catalog.safeCage(unsafe)).as(unsafe.name()).isFalse();
        }
        var yaml = yaml();
        yaml.set("items.sea-glass.block", "BARREL");
        assertThatThrownBy(() -> Catalog.load(yaml)).hasMessageContaining("sea-glass").hasMessageContaining("full stained glass");
    }

    @Test
    void catalogRefusesUnboundedVisualsAndPackDependentModels() {
        var tooMany = yaml();
        tooMany.set("items.ember-burst.effect.count", 21);
        assertThatThrownBy(() -> Catalog.load(tooMany)).hasMessageContaining("Invalid range for count");

        var flash = yaml();
        flash.set("items.ember-burst.effect.particle", "FLASH");
        assertThatThrownBy(() -> Catalog.load(flash)).hasMessageContaining("Unsupported particle FLASH");

        var model = yaml();
        model.set("items.copper-top-hat.display.model", "nexus:custom/hat");
        assertThatThrownBy(() -> Catalog.load(model)).hasMessageContaining("vanilla item model");
    }

    @Test
    void storeLinksAlwaysUseTheDashboardOriginAndProductPath() {
        var settings = Settings.read(new YamlConfiguration(), "https://store.example.test/another-page");
        assertThat(settings.itemUrl("sea-glass")).hasToString("https://store.example.test/store/product/sea-glass");
        assertThatThrownBy(() -> Settings.read(new YamlConfiguration(), "http://store.example.test/"))
            .hasMessageContaining("HTTPS");
    }

    static YamlConfiguration yaml() {
        try (var reader = resource("/catalog.yml")) {
            return YamlConfiguration.loadConfiguration(reader);
        } catch (java.io.IOException problem) {
            throw new java.io.UncheckedIOException(problem);
        }
    }

    private static InputStreamReader resource(String name) {
        return new InputStreamReader(CatalogTest.class.getResourceAsStream(name), StandardCharsets.UTF_8);
    }
}
