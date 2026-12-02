package us.jcedeno.nexus.core.gui;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;

/** Base class for chest menus. Implementations render items in {@link #render(MenuView)}. */
public abstract class Menu {
    private final Component title;
    private final int rows;

    protected Menu(Component title, int rows) {
        if (rows < 1 || rows > 6) {
            throw new IllegalArgumentException("rows must be 1..6");
        }
        this.title = title;
        this.rows = rows;
    }

    public Component title() { return title; }

    public int rows() { return rows; }

    /** Called on open and on every {@link MenuView#refresh()}; place items via the view. */
    protected abstract void render(MenuView view);

    /** Optional auto-refresh period in ticks (0 = never). */
    public long refreshTicks() { return 0; }

    /** Opts a button-based menu into native Bedrock forms with the same selection handlers. */
    public boolean bedrockForm() { return false; }

    /** Lets an asynchronous menu wait for data before presenting its form. */
    public boolean formReady() { return true; }

    protected void onClose(Player player) {}
}
