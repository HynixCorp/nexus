package us.jcedeno.nexus.bots;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelDuplexHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelPromise;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.LongAdder;
import org.cloudburstmc.math.vector.Vector3d;
import org.geysermc.mcprotocollib.network.ClientSession;
import org.geysermc.mcprotocollib.network.Session;
import org.geysermc.mcprotocollib.network.event.session.ConnectedEvent;
import org.geysermc.mcprotocollib.network.event.session.DisconnectedEvent;
import org.geysermc.mcprotocollib.network.event.session.SessionAdapter;
import org.geysermc.mcprotocollib.network.factory.ClientNetworkSessionFactory;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.MinecraftConstants;
import org.geysermc.mcprotocollib.protocol.MinecraftProtocol;
import org.geysermc.mcprotocollib.protocol.data.game.ClientCommand;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.GameMode;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.PositionElement;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ClickItemAction;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.ContainerActionType;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundPingPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundPongPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundLoginPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundRespawnPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.ClientboundSystemChatPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerClosePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundContainerSetContentPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.ClientboundOpenScreenPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundChunkBatchFinishedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.ClientboundGameEventPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundChatCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundClientCommandPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundClientTickEndPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.ServerboundPlayerLoadedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundContainerClickPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.ServerboundContainerClosePacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundAcceptTeleportationPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.ServerboundChunkBatchReceivedPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.*;

/** Headless capacity driver with no terrain, inventory contents, or per-player packet history. */
final class Swarm {
    private Swarm() {}

    static void run(String[] args) throws InterruptedException {
        var options = new HashMap<String, String>();
        if (args.length % 2 == 0) throw new IllegalArgumentException("Swarm options require values");
        for (int i = 1; i < args.length; i += 2) {
            if (!Set.of("--host", "--port", "--bots", "--first", "--join-ms", "--seconds", "--mode").contains(args[i])
                    || options.putIfAbsent(args[i], args[i + 1]) != null) {
                throw new IllegalArgumentException("Unknown or repeated swarm option " + args[i]);
            }
        }
        String host = options.getOrDefault("--host", "127.0.0.1");
        int port = Integer.parseInt(options.getOrDefault("--port", "25565"));
        int count = Integer.parseInt(options.getOrDefault("--bots", "100"));
        int first = Integer.parseInt(options.getOrDefault("--first", "1"));
        int spacing = Integer.parseInt(options.getOrDefault("--join-ms", "100"));
        int seconds = Integer.parseInt(options.getOrDefault("--seconds", "180"));
        String mode = options.getOrDefault("--mode", "idle");
        if (count < 1 || count > 500 || first < 1 || first > 10000 || spacing < 0 || spacing > 10000
                || seconds < 1 || port < 1 || port > 65535 || !Set.of("idle", "store", "lobby", "uhc").contains(mode)) {
            throw new IllegalArgumentException("Invalid swarm count, name range, join spacing, duration, port, or mode");
        }

        var traffic = new Traffic();
        var clients = new ArrayList<Client>(count);
        try {
            for (int i = 0; i < count; i++) {
                var client = new Client(host, port, first + i, mode, traffic);
                clients.add(client);
                client.session.connect(false);
                if (i + 1 < count) Thread.sleep(spacing);
            }
            long deadline = System.nanoTime() + 90_000_000_000L;
            while (clients.stream().anyMatch(client -> !client.ready)) {
                checkConnections(clients);
                if (System.nanoTime() >= deadline) throw new IllegalStateException("Timed out waiting for all spawns");
                Thread.sleep(50);
            }
            System.out.printf("SWARM READY clients=%d first=%d mode=%s%n", count, first, mode);
            deadline = System.nanoTime() + seconds * 1_000_000_000L;
            long nextReport = 0;
            while (System.nanoTime() < deadline) {
                checkConnections(clients);
                clients.forEach(Client::tick);
                if (System.nanoTime() >= nextReport) {
                    report(clients, traffic);
                    nextReport = System.nanoTime() + 5_000_000_000L;
                }
                if (mode.equals("uhc") && clients.stream().anyMatch(client -> client.finished)) break;
                Thread.sleep(50);
            }
            report(clients, traffic);
            if ((mode.equals("store") || mode.equals("lobby")) && clients.stream().anyMatch(client -> !client.storeOpen)) {
                throw new IllegalStateException("Some clients did not have the store open at the end");
            }
            if (mode.equals("uhc") && clients.stream().noneMatch(client -> client.finished)) {
                throw new IllegalStateException("UHC did not finish before the swarm deadline");
            }
        } finally {
            clients.forEach(client -> client.session.disconnect("Swarm finished"));
        }
    }

    private static void checkConnections(List<Client> clients) {
        for (var client : clients) {
            if (client.disconnect != null) throw new IllegalStateException(client.name + " disconnected: " + client.disconnect);
        }
    }

    private static void report(List<Client> clients, Traffic traffic) {
        long stores = clients.stream().filter(client -> client.storeOpen).count();
        long companions = clients.stream().filter(client -> client.companion).count();
        long hits = clients.stream().mapToLong(client -> client.hits).sum();
        long attacks = clients.stream().mapToLong(client -> client.attacks).sum();
        System.out.printf("SWARM SAMPLE epoch_ms=%d store_open=%d companions=%d hits=%d attacks=%d rx_bytes=%d tx_bytes=%d%n",
            System.currentTimeMillis(), stores, companions, hits, attacks, traffic.received.sum(), traffic.sent.sum());
    }

    private static final class Traffic extends ChannelDuplexHandler {
        private final LongAdder received;
        private final LongAdder sent;

        Traffic() {
            this(new LongAdder(), new LongAdder());
        }

        Traffic(LongAdder received, LongAdder sent) {
            this.received = received;
            this.sent = sent;
        }

        @Override public void channelRead(ChannelHandlerContext ctx, Object message) throws Exception {
            if (message instanceof ByteBuf bytes) received.add(bytes.readableBytes());
            super.channelRead(ctx, message);
        }

        @Override public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) throws Exception {
            if (message instanceof ByteBuf bytes) sent.add(bytes.readableBytes());
            super.write(ctx, message, promise);
        }
    }

    private static final class Client extends SessionAdapter {
        final String name, mode;
        final ClientSession session;
        final Traffic traffic;
        final Map<Integer, Vector3d> nearby = new HashMap<>();
        final int index;
        volatile boolean ready, finished, storeOpen, companion;
        volatile String disconnect;
        volatile int hits, attacks;
        private boolean loaded, spectator, pvp;
        private long nextAction;
        private int entityId;
        private int stage, container, containerState = -1;
        private String menu = "";
        private Vector3d position = Vector3d.ZERO;
        private float yaw, pitch;

        Client(String host, int port, int index, String mode, Traffic traffic) {
            this.index = index;
            this.name = "NexusSwarm%03d".formatted(index);
            this.mode = mode;
            this.traffic = traffic;
            session = ClientNetworkSessionFactory.factory().setAddress(host, port)
                .setProtocol(new MinecraftProtocol(name)).create();
            session.setFlag(MinecraftConstants.FOLLOW_TRANSFERS, false);
            session.addListener(this);
        }

        @Override public void connected(ConnectedEvent event) {
            session.getChannel().pipeline().addFirst("swarm-traffic", new Traffic(traffic.received, traffic.sent));
        }

        @Override public void disconnected(DisconnectedEvent event) {
            disconnect = Bot.plain(event.getReason()) + (event.getCause() == null ? "" : " " + event.getCause());
        }

        @Override public synchronized void packetReceived(Session source, Packet packet) {
            switch (packet) {
                case ClientboundLoginPacket p -> {
                    entityId = p.getEntityId();
                    spectator = p.getCommonPlayerSpawnInfo().getGameMode() == GameMode.SPECTATOR;
                }
                case ClientboundRespawnPacket p -> {
                    loaded = false;
                    nearby.clear();
                    spectator = p.getCommonPlayerSpawnInfo().getGameMode() == GameMode.SPECTATOR;
                }
                case ClientboundGameEventPacket p -> {
                    if (p.getValue() instanceof GameMode gameMode) spectator = gameMode == GameMode.SPECTATOR;
                }
                case ClientboundPlayerPositionPacket p -> {
                    var flags = p.getRelatives();
                    var delta = p.getPosition();
                    position = delta.add(flags.contains(PositionElement.X) ? position.getX() : 0,
                        flags.contains(PositionElement.Y) ? position.getY() : 0,
                        flags.contains(PositionElement.Z) ? position.getZ() : 0);
                    yaw = p.getYRot() + (flags.contains(PositionElement.Y_ROT) ? yaw : 0);
                    pitch = p.getXRot() + (flags.contains(PositionElement.X_ROT) ? pitch : 0);
                    session.send(new ServerboundAcceptTeleportationPacket(p.getId(), position.getX(), position.getY(), position.getZ(), yaw, pitch));
                    if (!loaded) session.send(ServerboundPlayerLoadedPacket.INSTANCE);
                    loaded = ready = true;
                }
                case ClientboundChunkBatchFinishedPacket p -> session.send(new ServerboundChunkBatchReceivedPacket(8f));
                case ClientboundPingPacket p -> session.send(new ServerboundPongPacket(p.getId()));
                case ClientboundOpenScreenPacket p -> {
                    menu = Bot.plain(p.getTitle());
                    container = p.getContainerId();
                    containerState = -1;
                    storeOpen = menu.endsWith("/ Store");
                }
                case ClientboundContainerSetContentPacket p -> {
                    if (p.getContainerId() == container) containerState = p.getStateId();
                }
                case ClientboundContainerClosePacket p -> {
                    if (p.getContainerId() == container) {
                        container = 0;
                        menu = "";
                        storeOpen = false;
                    }
                }
                case ClientboundSystemChatPacket p -> {
                    if (mode.equals("lobby") && !p.isOverlay() && Bot.plain(p.getContent()).startsWith("Equipped ")) companion = true;
                    if (mode.equals("uhc")) combatPacket(packet);
                }
                default -> {
                    if (mode.equals("uhc")) combatPacket(packet);
                }
            }
        }

        private void combatPacket(Packet packet) {
            switch (packet) {
                case ClientboundSystemChatPacket p -> {
                    if (p.isOverlay()) return;
                    String message = Bot.plain(p.getContent());
                    if (message.contains("PvP is now enabled")) pvp = true;
                    if (message.contains(" Winner:") || message.contains("The match ended in a draw")) finished = true;
                    if (index == 1 && (finished || message.contains("Scatter is complete") || message.contains("Scattering teams")
                            || message.contains("PvP is now enabled") || message.contains("The border is moving"))) {
                        System.out.printf("SWARM EVENT epoch_ms=%d %s%n", System.currentTimeMillis(), message);
                    }
                }
                case ClientboundAddEntityPacket p -> {
                    if (p.getType() == EntityType.PLAYER) nearby.put(p.getEntityId(), Vector3d.from(p.getX(), p.getY(), p.getZ()));
                }
                case ClientboundRemoveEntitiesPacket p -> {
                    for (int id : p.getEntityIds()) nearby.remove(id);
                }
                case ClientboundEntityPositionSyncPacket p ->
                    nearby.computeIfPresent(p.getId(), (id, pos) ->
                        p.getEndPosition() != null ? p.getEndPosition() : p.getSteps().isEmpty() ? pos : p.getSteps().getLast().position());
                case ClientboundTeleportEntityPacket p -> nearby.computeIfPresent(p.getId(), (id, previous) -> {
                    var flags = p.getRelatives();
                    return p.getPosition().add(flags.contains(PositionElement.X) ? previous.getX() : 0,
                        flags.contains(PositionElement.Y) ? previous.getY() : 0,
                        flags.contains(PositionElement.Z) ? previous.getZ() : 0);
                });
                case ClientboundMoveEntityPosPacket p -> nearby.computeIfPresent(p.getEntityId(), (id, previous) -> {
                    var moved = previous.add(p.getMoveX(), p.getMoveY(), p.getMoveZ());
                    if (p.getSteps() != null) for (var step : p.getSteps()) moved = moved.add(step.moveX(), step.moveY(), step.moveZ());
                    return moved;
                });
                case ClientboundMoveEntityPosRotPacket p -> nearby.computeIfPresent(p.getEntityId(), (id, previous) -> {
                    var moved = previous.add(p.getMoveX(), p.getMoveY(), p.getMoveZ());
                    if (p.getSteps() != null) for (var step : p.getSteps()) moved = moved.add(step.moveX(), step.moveY(), step.moveZ());
                    return moved;
                });
                case ClientboundDamageEventPacket p -> {
                    if (p.getEntityId() == entityId && nearby.containsKey(p.getSourceDirectId())) hits++;
                }
                case ClientboundPlayerCombatKillPacket p -> session.send(new ServerboundClientCommandPacket(ClientCommand.PERFORM_RESPAWN));
                default -> { }
            }
        }

        synchronized void tick() {
            if (!loaded || !session.isConnected()) return;
            long now = System.nanoTime();
            if (now >= nextAction && !storeOpen) {
                if (mode.equals("lobby") && stage < 5) {
                    if (equipCompanion()) nextAction = now + 550_000_000L;
                } else if (mode.equals("lobby") || mode.equals("store")) {
                    session.send(new ServerboundChatCommandPacket("lobby store"));
                    nextAction = now + 2_000_000_000L;
                }
            }
            if (now >= nextAction && pvp && !spectator) {
                attack();
                nextAction = now + 650_000_000L;
            }
            session.send(ServerboundClientTickEndPacket.INSTANCE);
        }

        private boolean equipCompanion() {
            switch (stage) {
                case 0 -> session.send(new ServerboundChatCommandPacket("wardrobe"));
                case 1 -> {
                    if (!menu.equals("Wardrobe") || !click(8)) return false;
                }
                case 2 -> {
                    if (!menu.equals("Companions and hats") || !click(0)) return false;
                }
                case 3 -> {
                    if (menu.equals("Companions and hats") || !click(13)) return false;
                }
                case 4 -> {
                    if (!companion) return false;
                    session.send(new ServerboundContainerClosePacket(container));
                }
                default -> { return false; }
            }
            stage++;
            return true;
        }

        private boolean click(int slot) {
            if (container == 0 || containerState < 0) return false;
            session.send(new ServerboundContainerClickPacket(container, containerState, slot, ContainerActionType.CLICK_ITEM,
                ClickItemAction.LEFT_CLICK, null, Map.of()));
            return true;
        }


        private void attack() {
            int target = -1;
            double distance = 9;
            for (var entry : nearby.entrySet()) {
                double square = position.distanceSquared(entry.getValue());
                if (square < distance) {
                    distance = square;
                    target = entry.getKey();
                }
            }
            if (target < 0) return;
            var delta = nearby.get(target).sub(position);
            yaw = (float) Math.toDegrees(Math.atan2(-delta.getX(), delta.getZ()));
            pitch = (float) -Math.toDegrees(Math.atan2(delta.getY(), Math.hypot(delta.getX(), delta.getZ())));
            session.send(new ServerboundMovePlayerRotPacket(true, false, yaw, pitch));
            session.send(new ServerboundAttackPacket(target));
            attacks++;
        }
    }
}
