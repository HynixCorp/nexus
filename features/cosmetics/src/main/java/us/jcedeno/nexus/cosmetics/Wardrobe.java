package us.jcedeno.nexus.cosmetics;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Predicate;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.event.ClickEvent;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import us.jcedeno.nexus.core.NexusApi;
import us.jcedeno.nexus.core.gui.Menu;
import us.jcedeno.nexus.core.gui.MenuView;
import us.jcedeno.nexus.core.item.ItemBuilder;
import us.jcedeno.nexus.cosmetics.Catalog.Slot;
import us.jcedeno.nexus.proto.v1.EconomyPrice;

final class Wardrobe {
    private static final String PREFIX = "NexusCosmetics:wardrobe.";
    private static final int PAGE_SIZE = 18;

    private final NexusApi api;
    private final Settings settings;
    private final Catalog catalog;
    private final Loadouts loadouts;
    private final Visuals visuals;
    private final Effects effects;
    private final BooleanSupplier lobby;
    private final Predicate<Player> togglePrivacy;
    private final Predicate<UUID> hidden;
    private final Function<Catalog.Item, EconomyPrice> price;
    private final Map<UUID, MenuView> opened = new HashMap<>();

    Wardrobe(NexusApi api, Settings settings, Catalog catalog, Loadouts loadouts, Visuals visuals, Effects effects,
             BooleanSupplier lobby, Predicate<Player> togglePrivacy, Predicate<UUID> hidden,
             Function<Catalog.Item, EconomyPrice> price) {
        this.api = api;
        this.settings = settings;
        this.catalog = catalog;
        this.loadouts = loadouts;
        this.visuals = visuals;
        this.effects = effects;
        this.lobby = lobby;
        this.togglePrivacy = togglePrivacy;
        this.hidden = hidden;
        this.price = price;
    }

    int open(Player player) {
        api.menus().open(player, new Screen(text(player, "title")) {
            @Override
            void draw(MenuView view) {
                int index = 0;
                for (Slot slot : Slot.values()) {
                    if (catalog.in(slot).isEmpty()) continue;
                    var lore = slot.lobbyOnly() ? List.of(text(player, "lobby-label")) : List.<Component>of();
                    view.set(index++, ItemBuilder.of(slot.icon).name(text(player, "slot." + slot.id())).lore(lore).build(),
                        click -> openSlot(player, slot));
                }
                boolean hides = hidden.test(player.getUniqueId());
                view.set(22, icon(player, hides ? Material.ENDER_EYE : Material.ENDER_PEARL,
                    hides ? "show-others" : "hide-others"), click -> {
                    toggle(player);
                    view.refresh();
                });
            }
        });
        return 1;
    }

    int toggle(Player player) {
        player.sendMessage(text(player, togglePrivacy.test(player) ? "now-hidden" : "now-shown"));
        return 1;
    }

    int activate(Player player, Slot slot) {
        var result = effects.activate(player, slot, Bukkit.getCurrentTick());
        switch (result) {
            case PLAYED -> { return 1; }
            case LOBBY_ONLY -> player.sendMessage(text(player, "lobby-only"));
            case UNEQUIPPED -> player.sendMessage(text(player, "equip-first"));
            case COOLDOWN -> player.sendMessage(text(player, "cooldown"));
            case SUPPRESSED -> player.sendMessage(text(player, "visual-unavailable"));
        }
        return 0;
    }

    private void openSlot(Player player, Slot slot) {
        api.menus().open(player, new Screen(text(player, "slot." + slot.id())) {
            private int page;

            @Override
            void draw(MenuView view) {
                var items = catalog.in(slot);
                var snapshot = loadouts.snapshot(player.getUniqueId());
                int start = page * PAGE_SIZE;
                for (int i = start; i < Math.min(start + PAGE_SIZE, items.size()); i++) {
                    var item = items.get(i);
                    view.set(i - start, tile(player, item, snapshot), click -> detail(player, item));
                }
                back(view);
                if (page > 0) {
                    view.set(21, icon(player, Material.ARROW, "previous"), click -> { page--; view.refresh(); });
                }
                if (start + PAGE_SIZE < items.size()) {
                    view.set(23, icon(player, Material.ARROW, "next"), click -> { page++; view.refresh(); });
                }
            }
        });
    }

    private void detail(Player player, Catalog.Item item) {
        api.menus().open(player, new Screen(text(player, "item", Placeholder.unparsed("name", item.name()))) {
            @Override
            void draw(MenuView view) {
                UUID id = player.getUniqueId();
                var snapshot = loadouts.snapshot(id);
                view.set(4, tile(player, item, snapshot));
                if (item.slot().lobbyOnly() && !lobby.getAsBoolean()) {
                    view.set(11, icon(player, Material.BARRIER, "preview-in-lobby"));
                } else {
                    view.set(11, icon(player, Material.SPYGLASS, "preview"), click -> preview(view, item));
                }
                if (snapshot == null) {
                    boolean loading = loadouts.busy(id);
                    view.set(13, icon(player, loading ? Material.CLOCK : Material.BARRIER,
                        loading ? "loading" : "retry"), click -> {
                        loadouts.refresh(id, false);
                        view.refresh();
                    });
                } else if (snapshot.owned().contains(item.id())) {
                    boolean equipped = snapshot.equipped(catalog, item.slot()) == item;
                    if (!api.standalone() && !lobby.getAsBoolean()) {
                        view.set(13, icon(player, Material.BARRIER, "equip-in-lobby"));
                    } else if (loadouts.busy(id)) {
                        view.set(13, icon(player, Material.CLOCK, "saving"));
                    } else {
                        view.set(13, icon(player, equipped ? Material.RED_DYE : Material.LIME_DYE,
                            equipped ? "unequip" : "equip"), click -> change(view, item, !equipped));
                    }
                    if (equipped && lobby.getAsBoolean() && (item.slot() == Slot.GADGET || item.slot() == Slot.EMOTE)) {
                        view.set(15, icon(player, Material.BLAZE_POWDER, "use"), click -> {
                            if (activate(player, item.slot()) == 1) view.close();
                        });
                    }
                } else {
                    boolean configured = settings.itemUrl(item.id()) != null && price.apply(item) != null;
                    view.set(15, icon(player, configured ? Material.EMERALD : Material.BARRIER,
                        configured ? "store" : "store-unavailable"), configured ? click -> store(view, item) : null);
                }
                back(view);
            }
        });
    }

    private void change(MenuView view, Catalog.Item item, boolean equip) {
        Player player = view.viewer();
        loadouts.change(player.getUniqueId(), item, equip, result -> {
            String key = switch (result) {
                case APPLIED -> equip ? "equipped-note" : "unequipped-note";
                case BUSY -> "saving";
                case LOCKED -> "locked";
                case UNAVAILABLE -> "save-failed";
            };
            player.sendMessage(text(player, key, Placeholder.unparsed("name", item.name())));
            view.refresh();
        });
        view.refresh();
    }

    private void preview(MenuView view, Catalog.Item item) {
        Player player = view.viewer();
        view.close();
        if (item.effect() != null) {
            var origin = player.getLocation();
            if (!visuals.emit(player, origin.add(origin.getDirection()).add(0, 1, 0), item.effect(), true, true)) {
                player.sendMessage(text(player, "visual-unavailable"));
            }
        } else if (item.cage() != null || item.model() != null) {
            if (!visuals.previewDisplay(player, item, Bukkit.getCurrentTick())) {
                player.sendMessage(text(player, "visual-unavailable"));
            }
        } else if (item.chatColor() != null) {
            player.sendMessage(text(player, "chat-preview",
                Placeholder.component("name", Component.text(player.getName(), item.nameColor())),
                Placeholder.styling("chatshade", item.chatColor())));
        } else {
            player.sendMessage(text(player, "badge-preview", Placeholder.unparsed("name", player.getName()),
                Placeholder.component("badge", item.badge())));
        }
    }

    private void store(MenuView view, Catalog.Item item) {
        var url = settings.itemUrl(item.id());
        if (url == null || price.apply(item) == null) return;
        view.close();
        Player player = view.viewer();
        player.sendMessage(text(player, "store-link", Placeholder.unparsed("name", item.name()))
            .clickEvent(ClickEvent.openUrl(url.toASCIIString())));
    }

    private ItemStack tile(Player player, Catalog.Item item, OwnershipProvider.Snapshot snapshot) {
        boolean owned = snapshot != null && snapshot.owned().contains(item.id());
        boolean equipped = owned && snapshot.equipped(catalog, item.slot()) == item;
        String state = snapshot == null ? "unknown" : equipped ? "equipped" : owned ? "owned" : "locked";
        String rarity = item.rarity().name().toLowerCase(java.util.Locale.ROOT);
        List<Component> lore = new ArrayList<>();
        lore.add(text(player, "rarity." + rarity));
        lore.add(text(player, state));
        if (!owned && snapshot != null) {
            var offer = price.apply(item);
            if (offer != null) {
                if (offer.getCoins() > 0) lore.add(text(player, "coins", Placeholder.unparsed("price", Long.toString(offer.getCoins()))));
                if (offer.getGems() > 0) lore.add(text(player, "gems", Placeholder.unparsed("price", Long.toString(offer.getGems()))));
            }
        }
        return ItemBuilder.of(item.icon()).name(text(player, "item", Placeholder.unparsed("name", item.name())))
            .lore(lore).glow(equipped).build();
    }

    private ItemStack icon(Player player, Material icon, String key) {
        return ItemBuilder.of(icon).name(text(player, key)).build();
    }

    private Component text(Player player, String key, TagResolver... tags) {
        return api.messages().translate(player, PREFIX + key, tags);
    }

    private void back(MenuView view) {
        view.set(18, icon(view.viewer(), Material.ARROW, "back"), click -> api.menus().back(click.player()));
    }

    void close() {
        List.copyOf(opened.values()).forEach(MenuView::close);
        opened.clear();
    }

    private abstract class Screen extends Menu {
        Screen(Component title) {
            super(title, 3);
        }

        @Override public final boolean bedrockForm() { return true; }

        @Override
        protected final void render(MenuView view) {
            opened.put(view.viewer().getUniqueId(), view);
            draw(view);
        }

        @Override
        protected final void onClose(Player player) {
            opened.remove(player.getUniqueId());
        }

        @Override
        public final long refreshTicks() {
            return 15;
        }

        abstract void draw(MenuView view);
    }
}
