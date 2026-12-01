package us.jcedeno.nexus.bots;

import java.util.*;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.cloudburstmc.math.vector.Vector3d;
import org.geysermc.mcprotocollib.network.*;
import org.geysermc.mcprotocollib.network.event.session.*;
import org.geysermc.mcprotocollib.network.factory.ClientNetworkSessionFactory;
import org.geysermc.mcprotocollib.network.packet.Packet;
import org.geysermc.mcprotocollib.protocol.*;
import org.geysermc.mcprotocollib.protocol.data.game.ClientCommand;
import org.geysermc.mcprotocollib.protocol.data.game.entity.player.*;
import org.geysermc.mcprotocollib.protocol.data.game.entity.type.EntityType;
import org.geysermc.mcprotocollib.protocol.data.game.inventory.*;
import org.geysermc.mcprotocollib.protocol.packet.common.clientbound.ClientboundPingPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundPongPacket;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.entity.player.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.inventory.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.scoreboard.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.title.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.inventory.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.level.*;
import org.geysermc.mcprotocollib.protocol.packet.ingame.serverbound.player.*;

/** A single offline client. Packet callbacks and scenario actions share this object's monitor. */
final class Bot extends SessionAdapter implements AutoCloseable {
    final String name;
    final ClientSession session;
    final Journal journal = new Journal();
    private final Sidebar sidebar = new Sidebar(journal);
    private final Map<Integer, Vector3d> players = new HashMap<>();
    private Vector3d position = Vector3d.ZERO;
    private float yaw, pitch;
    private long nextSwing;
    private boolean moved, turned, onGround, spectating;
    private int container, stateId, sequence, ownId;
    volatile boolean ready;
    volatile String disconnect;
    volatile int meleeHits;
    private int swings;

    Bot(String name, String host, int port) {
        this.name = name;
        session = ClientNetworkSessionFactory.factory().setAddress(host, port)
            .setProtocol(new MinecraftProtocol(name)).create();
        session.setFlag(MinecraftConstants.FOLLOW_TRANSFERS, false);
        session.addListener(this);
    }

    private static String plain(Component text) {
        return text == null ? "" : PlainTextComponentSerializer.plainText().serialize(text);
    }

    @Override public synchronized void packetReceived(Session source, Packet packet) {
        switch (packet) {
            case ClientboundLoginPacket p -> {
                ownId = p.getEntityId();
                spectating = p.getCommonPlayerSpawnInfo().getGameMode() == GameMode.SPECTATOR;
            }
            case ClientboundRespawnPacket p -> {
                ready = false;
                players.clear();
                container = 0;
                spectating = p.getCommonPlayerSpawnInfo().getGameMode() == GameMode.SPECTATOR;
            }
            case ClientboundGameEventPacket p -> {
                if (p.getValue() instanceof GameMode mode) spectating = mode == GameMode.SPECTATOR;
            }
            case ClientboundPlayerPositionPacket p -> {
                var relative = p.getRelatives();
                position = absolute(position, p.getPosition(), relative);
                yaw = p.getYRot() + (relative.contains(PositionElement.Y_ROT) ? yaw : 0);
                pitch = p.getXRot() + (relative.contains(PositionElement.X_ROT) ? pitch : 0);
                send(new ServerboundAcceptTeleportationPacket(p.getId(), position.getX(), position.getY(), position.getZ(), yaw, pitch));
                moved = turned = false;
                if (!ready) {
                    send(ServerboundPlayerLoadedPacket.INSTANCE);
                    journal.add("spawn", name);
                }
                ready = true;
            }
            case ClientboundChunkBatchFinishedPacket p -> send(new ServerboundChunkBatchReceivedPacket(8f));
            case ClientboundPingPacket p -> send(new ServerboundPongPacket(p.getId()));
            case ClientboundSystemChatPacket p -> journal.add(p.isOverlay() ? "actionbar" : "chat", plain(p.getContent()));
            case ClientboundPlayerChatPacket p -> journal.add("chat",
                p.getUnsignedContent() == null ? p.getContent() : plain(p.getUnsignedContent()));
            case ClientboundDisguisedChatPacket p -> journal.add("chat", plain(p.getMessage()));
            case ClientboundSetTitleTextPacket p -> journal.add("title", plain(p.getText()));
            case ClientboundSetSubtitleTextPacket p -> journal.add("subtitle", plain(p.getText()));
            case ClientboundSetActionBarTextPacket p -> journal.add("actionbar", plain(p.getText()));
            case ClientboundBossEventPacket p -> { if (p.getTitle() != null) journal.add("boss", plain(p.getTitle())); }
            case ClientboundSetDisplayObjectivePacket p -> sidebar.display(p);
            case ClientboundSetObjectivePacket p -> sidebar.objective(p);
            case ClientboundSetScorePacket p -> sidebar.score(p);
            case ClientboundSetPlayerTeamPacket p -> sidebar.team(p);
            case ClientboundResetScorePacket p -> sidebar.reset(p);
            case ClientboundOpenScreenPacket p -> {
                container = p.getContainerId();
                stateId = -1;
                journal.add("menu", plain(p.getTitle()));
            }
            case ClientboundContainerSetContentPacket p -> { if (p.getContainerId() == container) stateId = p.getStateId(); }
            case ClientboundContainerSetSlotPacket p -> { if (p.getContainerId() == container) stateId = p.getStateId(); }
            case ClientboundContainerClosePacket p -> container = 0;
            case ClientboundAddEntityPacket p -> {
                if (p.getType() == EntityType.PLAYER) players.put(p.getEntityId(), Vector3d.from(p.getX(), p.getY(), p.getZ()));
            }
            case ClientboundRemoveEntitiesPacket p -> { for (int id : p.getEntityIds()) players.remove(id); }
            case ClientboundEntityPositionSyncPacket p -> players.computeIfPresent(p.getId(), (id, pos) ->
                p.getEndPosition() != null ? p.getEndPosition() : p.getSteps().isEmpty() ? pos : p.getSteps().getLast().position());
            case ClientboundTeleportEntityPacket p -> players.computeIfPresent(p.getId(), (id, pos) ->
                absolute(pos, p.getPosition(), p.getRelatives()));
            case ClientboundMoveEntityPosPacket p -> players.computeIfPresent(p.getEntityId(), (id, pos) -> {
                var end = pos.add(p.getMoveX(), p.getMoveY(), p.getMoveZ());
                if (p.getSteps() != null) for (var step : p.getSteps()) end = end.add(step.moveX(), step.moveY(), step.moveZ());
                return end;
            });
            case ClientboundMoveEntityPosRotPacket p -> players.computeIfPresent(p.getEntityId(), (id, pos) -> {
                var end = pos.add(p.getMoveX(), p.getMoveY(), p.getMoveZ());
                if (p.getSteps() != null) for (var step : p.getSteps()) end = end.add(step.moveX(), step.moveY(), step.moveZ());
                return end;
            });
            case ClientboundDamageEventPacket p -> {
                if (p.getEntityId() == ownId && players.containsKey(p.getSourceDirectId())) meleeHits++;
            }
            case ClientboundPlayerCombatKillPacket p -> send(new ServerboundClientCommandPacket(ClientCommand.PERFORM_RESPAWN));
            default -> { }
        }
    }

    private static Vector3d absolute(Vector3d base, Vector3d delta, List<PositionElement> flags) {
        return delta.add(flags.contains(PositionElement.X) ? base.getX() : 0,
            flags.contains(PositionElement.Y) ? base.getY() : 0, flags.contains(PositionElement.Z) ? base.getZ() : 0);
    }

    @Override public void disconnected(DisconnectedEvent event) {
        disconnect = plain(event.getReason()) + (event.getCause() == null ? "" : " " + event.getCause());
        journal.add("disconnect", disconnect);
    }

    private void send(Packet packet) { session.send(packet); }

    synchronized void move(double dx, double dy, double dz, boolean ground) {
        position = position.add(dx, dy, dz);
        onGround = ground;
        moved = true;
    }

    synchronized void look(float angle, float elevation) {
        yaw = angle;
        pitch = elevation;
        turned = true;
    }

    synchronized void tick() {
        if (!ready || !session.isConnected() || disconnect != null) return;
        if (moved) {
            send(new ServerboundMovePlayerPosRotPacket(onGround, false, position.getX(), position.getY(), position.getZ(), yaw, pitch));
        } else if (turned) {
            send(new ServerboundMovePlayerRotPacket(onGround, false, yaw, pitch));
        }
        moved = turned = false;
        send(ServerboundClientTickEndPacket.INSTANCE);
    }

    synchronized void attack(boolean approach) {
        if (spectating || !ready) return;
        var nearest = players.entrySet().stream().min(Comparator.comparingDouble(e -> position.distanceSquared(e.getValue())));
        if (nearest.isEmpty()) return;
        var target = nearest.get();
        var delta = target.getValue().sub(position);
        double horizontal = Math.hypot(delta.getX(), delta.getZ());
        look((float) Math.toDegrees(Math.atan2(-delta.getX(), delta.getZ())),
            (float) -Math.toDegrees(Math.atan2(delta.getY(), horizontal)));
        if (delta.lengthSquared() <= 9) {
            long now = System.nanoTime();
            if (now >= nextSwing) {
                send(new ServerboundAttackPacket(target.getKey()));
                swings++;
                nextSwing = now + 650_000_000L;
            }
        }
        else if (approach && horizontal > 1) move(delta.getX() / horizontal * .18, 0, delta.getZ() / horizontal * .18, true);
    }

    synchronized String combatEvidence() {
        double distance = players.values().stream().mapToDouble(position::distance).min().orElse(Double.NaN);
        return "%s pos=(%.1f, %.1f, %.1f), tracked=%d, nearest=%.1f, attacks=%d, hits received=%d".formatted(
            name, position.getX(), position.getY(), position.getZ(), players.size(), distance, swings, meleeHits);
    }

    void command(String command) { send(new ServerboundChatCommandPacket(command)); }
    void chat(String text) { send(new ServerboundChatPacket(text, System.currentTimeMillis(), 0, null, 0, new BitSet(), 0)); }
    synchronized void use(int slot) {
        if (slot < 0 || slot > 8) throw new IllegalArgumentException("Hotbar slots range from 0 to 8");
        send(new ServerboundSetCarriedItemPacket(slot));
        send(new ServerboundUseItemPacket(Hand.MAIN_HAND, ++sequence, yaw, pitch));
    }
    synchronized boolean menuReady() { return container != 0 && stateId >= 0; }
    synchronized void click(int slot) {
        if (!menuReady()) throw new IllegalStateException("No synchronized container");
        send(new ServerboundContainerClickPacket(container, stateId, slot, ContainerActionType.CLICK_ITEM,
            ClickItemAction.LEFT_CLICK, null, Map.of()));
    }
    synchronized void closeMenu() {
        send(new ServerboundContainerClosePacket(container));
        container = 0;
    }
    @Override public void close() { session.disconnect("Scenario finished"); }
}
