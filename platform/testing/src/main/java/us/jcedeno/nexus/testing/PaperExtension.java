package us.jcedeno.nexus.testing;

import java.util.function.Consumer;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.mockbukkit.mockbukkit.MockBukkit;
import org.mockbukkit.mockbukkit.ServerMock;

/** Boots and tears down one MockBukkit server, with support for Paper lifecycle registrations. */
public final class PaperExtension implements BeforeEachCallback, AfterEachCallback {
    private ServerMock server;

    @Override public void beforeEach(ExtensionContext context) { server = MockBukkit.mock(new PaperTestServer()); }
    @Override public void afterEach(ExtensionContext context) { MockBukkit.unmock(); server = null; }

    public ServerMock server() { return server; }

    /** Runs setup inside plugin enable, where Paper allows registering lifecycle handlers. */
    public void enable(Consumer<JavaPlugin> setup) {
        Harness.setup.set(setup);
        try {
            MockBukkit.loadSimple(Harness.class);
        } finally {
            Harness.setup.remove();
        }
    }

    /** Plugin entry point used for testing modules independently of Paper plugin metadata. */
    public static class Harness extends JavaPlugin {
        private static final ThreadLocal<Consumer<JavaPlugin>> setup = new ThreadLocal<>();

        @Override public void onEnable() { setup.get().accept(this); }
    }
}
