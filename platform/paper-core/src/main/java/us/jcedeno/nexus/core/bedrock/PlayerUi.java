package us.jcedeno.nexus.core.bedrock;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.messaging.PluginMessageListener;
import org.bukkit.scheduler.BukkitTask;

/** Native Bedrock forms supplied by Floodgate on the trusted Velocity connection. Use on the Paper thread. */
public final class PlayerUi implements Listener, PluginMessageListener, AutoCloseable {
    static final String CHANNEL = "nexus:bedrock";
    private static final int QUERY = 0;
    private static final int FORM = 1;
    private static final int REPLY = 2;
    private static final int EDITION = 3;
    private static final int FORM_TICKS = 120 * 20;

    private record Pending(UUID token, IntConsumer answer, BukkitTask expiry) {}

    private final Plugin plugin;
    private final Set<Player> bedrock = new HashSet<>();
    private final Map<Player, Pending> pending = new HashMap<>();

    /** Registers the form bridge on a backend that trusts modern Velocity forwarding. */
    public PlayerUi(Plugin plugin) {
        this.plugin = plugin;
        var server = plugin.getServer();
        server.getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, this);
        server.getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        server.getServicesManager().register(PlayerUi.class, this, plugin, ServicePriority.Normal);
        server.getPluginManager().registerEvents(this, plugin);
        server.getOnlinePlayers().forEach(this::requestEdition);
    }

    /** Returns the edition of the current session once the proxy has announced it. */
    public static boolean isBedrock(Player player) {
        var ui = Bukkit.getServicesManager().load(PlayerUi.class);
        return ui != null && ui.bedrock.contains(player);
    }

    /**
     * Opens a native form when the trusted proxy identified this player as Bedrock.
     * A false return allows a local fallback. On dismissal the result is -1, on delivery failure it is -2.
     */
    public static boolean showForm(Player player, Component title, List<Component> body,
                                   List<Component> buttons, IntConsumer answer) {
        var ui = Bukkit.getServicesManager().load(PlayerUi.class);
        return ui != null && ui.bedrock.contains(player) && ui.send(player, title, body, buttons, answer);
    }

    @EventHandler
    void joined(PlayerJoinEvent event) {
        requestEdition(event.getPlayer());
    }

    @EventHandler
    void quit(PlayerQuitEvent event) {
        var player = event.getPlayer();
        bedrock.remove(player);
        var active = pending.remove(player);
        if (active != null) active.expiry().cancel();
    }

    private void requestEdition(Player player) {
        plugin.getServer().getScheduler().runTask(plugin, () -> {
            if (player.isOnline() && !bedrock.contains(player)) {
                player.sendPluginMessage(plugin, CHANNEL, new byte[]{QUERY});
            }
        });
    }

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] message) {
        if (!CHANNEL.equals(channel) || !player.isOnline()) return;
        if (message.length == 1 && message[0] == EDITION) {
            bedrock.add(player);
        } else if (message.length == 1 + 2 * Long.BYTES + Integer.BYTES && message[0] == REPLY) {
            var data = ByteBuffer.wrap(message, 1, message.length - 1);
            UUID token = new UUID(data.getLong(), data.getLong());
            Pending active = pending.get(player);
            if (active != null && token.equals(active.token())) {
                int result = data.getInt();
                plugin.getServer().getScheduler().runTask(plugin, () -> {
                    if (pending.remove(player, active)) {
                        active.expiry().cancel();
                        if (player.isOnline()) active.answer().accept(result);
                    }
                });
            }
        }
    }

    private boolean send(Player player, Component title, List<Component> body,
                         List<Component> buttons, IntConsumer answer) {
        if (!player.isOnline() || buttons.isEmpty() || buttons.size() > 54) return false;
        UUID token = UUID.randomUUID();
        byte[] message = encode(token, title, body, buttons);
        var expiry = plugin.getServer().getScheduler().runTaskLater(plugin, () -> {
            var active = pending.get(player);
            if (active != null && token.equals(active.token()) && pending.remove(player, active) && player.isOnline()) {
                active.answer().accept(-1);
            }
        }, FORM_TICKS);
        var active = new Pending(token, result -> answer.accept(result >= buttons.size() || result < -2 ? -1 : result), expiry);
        var previous = pending.put(player, active);
        if (previous != null) previous.expiry().cancel();
        player.sendPluginMessage(plugin, CHANNEL, message);
        return true;
    }

    private static byte[] encode(UUID token, Component title, List<Component> body, List<Component> buttons) {
        var buffer = new ByteArrayOutputStream();
        try (var data = new DataOutputStream(buffer)) {
            data.writeByte(FORM);
            data.writeLong(token.getMostSignificantBits());
            data.writeLong(token.getLeastSignificantBits());
            data.writeUTF(limit(plain(title), 128));
            data.writeUTF(limit(body.stream().map(PlayerUi::plain).collect(Collectors.joining("\n")), 2000));
            data.writeByte(buttons.size());
            for (var button : buttons) data.writeUTF(limit(plain(button), 96));
        } catch (IOException impossible) {
            throw new java.io.UncheckedIOException(impossible);
        }
        return buffer.toByteArray();
    }

    private static String plain(Component value) {
        return PlainTextComponentSerializer.plainText().serialize(value);
    }

    private static String limit(String value, int length) {
        if (value.length() <= length) return value;
        int end = Character.isHighSurrogate(value.charAt(length - 1)) ? length - 1 : length;
        return value.substring(0, end);
    }

    @Override
    public void close() {
        var server = plugin.getServer();
        server.getMessenger().unregisterIncomingPluginChannel(plugin, CHANNEL, this);
        server.getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
        server.getServicesManager().unregister(PlayerUi.class, this);
        HandlerList.unregisterAll(this);
        pending.values().forEach(active -> active.expiry().cancel());
        pending.clear();
        bedrock.clear();
    }
}
