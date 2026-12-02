package us.jcedeno.nexus.guard;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import org.bukkit.Bukkit;

/** Optional Grim 1.3 public event channel. Only immutable identities cross from Netty to Paper. */
final class GrimBridge {
    private record Flag(UUID player, String check) {}
    private final ArrayBlockingQueue<Flag> queue = new ArrayBlockingQueue<>(256);
    private final GuardPlugin plugin;
    private final Object bus;
    private final Method unregister;

    private GrimBridge(GuardPlugin plugin, ClassLoader loader) throws ReflectiveOperationException {
        this.plugin = plugin;
        String root = "ac.grim.grimac.api.";
        Object api = loader.loadClass(root + "GrimAPIProvider").getMethod("get").invoke(null);
        bus = loader.loadClass(root + "GrimAbstractAPI").getMethod("getEventBus").invoke(api);
        Class<?> busType = loader.loadClass(root + "event.EventBus");
        unregister = busType.getMethod("unregisterAllListeners", Object.class);
        Class<?> event = loader.loadClass(root + "event.events.FlagEvent");
        Class<?> handler = loader.loadClass(event.getName() + "$Handler");
        Method uuid = loader.loadClass(root + "GrimUser").getMethod("getUniqueId");
        Method name = loader.loadClass(root + "AbstractCheck").getMethod("getCheckName");
        Object listener = Proxy.newProxyInstance(loader, new Class<?>[]{handler}, (proxy, method, args) -> {
            return switch (method.getName()) {
                case "onFlag" -> {
                    boolean cancelled = (boolean)args[3];
                    if (!cancelled) queue.offer(new Flag((UUID)uuid.invoke(args[0]), String.valueOf(name.invoke(args[1]))));
                    yield cancelled;
                }
                case "hashCode" -> System.identityHashCode(proxy);
                case "equals" -> proxy == args[0];
                default -> "NexusGuard Grim listener";
            };
        });
        Object channel = busType.getMethod("get", Class.class).invoke(bus, event);
        int monitor = loader.loadClass(root + "event.ListenerPriority").getField("MONITOR").getInt(null);
        channel.getClass().getMethod("onFlag", Object.class, handler, int.class, boolean.class)
            .invoke(channel, plugin, listener, monitor, false);
    }

    static GrimBridge connect(GuardPlugin plugin) {
        var grim = Bukkit.getPluginManager().getPlugin("GrimAC");
        if (grim == null || !grim.isEnabled()) return null;
        try {
            return new GrimBridge(plugin, grim.getClass().getClassLoader());
        } catch (ReflectiveOperationException | LinkageError unsupported) {
            plugin.getLogger().warning("Grim flag channel unavailable: " + unsupported);
            return null;
        }
    }

    void drain() {
        for (int i = 0; i < 32; i++) {
            Flag flag = queue.poll();
            if (flag == null) break;
            var p = Bukkit.getPlayer(flag.player);
            if (p == null) continue;
            var s = plugin.observe(p);
            if (s != null) {
                s.grimCheck = flag.check;
                plugin.check(p, s, Check.GRIM, () -> 1);
            }
        }
    }

    void close() {
        try { unregister.invoke(bus, plugin); }
        catch (ReflectiveOperationException e) { plugin.getLogger().warning("Grim unregister failed: " + e); }
        queue.clear();
    }
}
