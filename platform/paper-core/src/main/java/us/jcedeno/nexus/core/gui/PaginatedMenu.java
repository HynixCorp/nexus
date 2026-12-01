package us.jcedeno.nexus.core.gui;

import java.util.List;
import java.util.concurrent.CompletionStage;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.logging.Level;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import us.jcedeno.nexus.core.item.ItemBuilder;
import us.jcedeno.nexus.core.scheduler.Schedulers;
import us.jcedeno.nexus.core.text.Messages;

/** A per-player menu with asynchronous page loading and a dedicated navigation row. */
public final class PaginatedMenu<T> extends Menu {
    private final Plugin plugin;
    private final Messages messages;
    private final PageLoader<T> loader;
    private final Function<T, ItemStack> icon;
    private final BiConsumer<T, MenuView.Click> click;
    private int index;
    private Page<T> page;
    private boolean loading;
    private boolean failed;
    private long generation;

    /** Creates a menu with 2–6 rows, reserving its bottom row for navigation. */
    public PaginatedMenu(Component title, int rows, Plugin plugin, Messages messages, PageLoader<T> loader,
                         Function<T, ItemStack> icon, BiConsumer<T, MenuView.Click> click) {
        super(title, rows);
        if (rows < 2) throw new IllegalArgumentException("Paginated menus require at least two rows");
        this.plugin = plugin;
        this.messages = messages;
        this.loader = loader;
        this.icon = icon;
        this.click = click;
    }

    @Override
    protected void render(MenuView view) {
        int capacity = (rows() - 1) * 9;
        Component pageNumber = messages.translate(view.viewer(), "nexus.menu.page",
            Placeholder.unparsed("number", Integer.toString(index + 1)));
        view.set(capacity + 4, ItemBuilder.of(Material.PAPER).name(pageNumber).build());
        if (index > 0) {
            view.set(capacity, label(view, Material.ARROW, "nexus.menu.previous"), click -> navigate(index - 1, view));
        }
        if (page != null) {
            if (page.entries().isEmpty()) view.set(capacity / 2, label(view, Material.GRAY_DYE, "nexus.menu.empty"));
            for (int slot = 0; slot < page.entries().size(); slot++) {
                T entry = page.entries().get(slot);
                view.set(slot, icon.apply(entry), click == null ? null : event -> click.accept(entry, event));
            }
            if (page.hasNext()) {
                view.set(capacity + 8, label(view, Material.ARROW, "nexus.menu.next"), click -> navigate(index + 1, view));
            }
        } else if (failed) {
            view.set(capacity / 2, label(view, Material.BARRIER, "nexus.menu.failed"), click -> navigate(index, view));
        } else {
            view.set(capacity / 2, label(view, Material.CLOCK, "nexus.menu.loading"));
            if (!loading) load(view, capacity);
        }
    }

    @Override
    protected void onClose(Player player) {
        generation++;
        loading = false;
    }

    private void navigate(int target, MenuView view) {
        index = target;
        generation++;
        page = null;
        failed = false;
        loading = false;
        view.refresh();
    }

    private void load(MenuView view, int capacity) {
        loading = true;
        long request = ++generation;
        int pageIndex = index;
        var future = Schedulers.async(plugin, () -> loader.load(pageIndex, capacity)).thenCompose(stage -> stage);
        Schedulers.onMain(plugin, future, (value, failure) -> {
            if (generation != request) return;
            loading = false;
            failed = failure != null || value == null || value.entries().size() > capacity;
            page = failed ? null : value;
            if (failure != null) plugin.getLogger().log(Level.FINE, "Nexus menu page load failed", failure);
            view.refresh();
        });
    }

    private ItemStack label(MenuView view, Material material, String key) {
        return ItemBuilder.of(material).name(messages.translate(view.viewer(), key)).build();
    }

    /** Loads a zero-based page on a worker thread. The size is the number of available content slots. */
    @FunctionalInterface
    public interface PageLoader<T> {
        /** Returns up to {@code pageSize} entries and whether a next page exists. */
        CompletionStage<Page<T>> load(int pageIndex, int pageSize);
    }

    /** Contents of a single page, copied on construction. */
    public record Page<T>(List<T> entries, boolean hasNext) {
        /** Snapshots the result so rendering can safely use it on the Paper thread. */
        public Page {
            entries = List.copyOf(entries);
        }
    }
}
