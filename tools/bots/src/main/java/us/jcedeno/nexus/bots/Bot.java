package us.jcedeno.nexus.bots;

import java.util.*;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.nbt.NbtMap;
import net.kyori.adventure.key.Key;
import org.geysermc.mcprotocollib.protocol.data.game.item.ItemStack;
import org.geysermc.mcprotocollib.protocol.data.game.item.component.DataComponentTypes;
import org.geysermc.mcprotocollib.protocol.data.game.entity.object.Direction;
import org.geysermc.mcprotocollib.protocol.packet.configuration.clientbound.ClientboundRegistryDataPacket;
import org.geysermc.mcprotocollib.protocol.packet.common.serverbound.ServerboundCustomClickActionPacket;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.TranslatableComponent;
import net.kyori.adventure.text.flattener.ComponentFlattener;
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
import org.geysermc.mcprotocollib.protocol.packet.ingame.clientbound.level.border.*;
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
    private final Terrain terrain = new Terrain();
    private final KnockbackMotion knockback = new KnockbackMotion();
    private final Map<Integer, String> bodies = new HashMap<>();
    private final Map<Integer, Integer> dimensions = new HashMap<>();
    private Vector3i waypoint;
    /** Cells that recently rejected a step, with the time each may be tried again. */
    private final Map<Vector3i, Long> blocked = new HashMap<>();
    private Vector3d progressFrom = Vector3d.ZERO;
    private long waypointSince, nextBridge, progressSince;
    private int hop;
    private static final double[] HOP = {.42, .33, .25, .16};
    private boolean bridging;
    private NbtMap dialog;
    private ItemStack[] slots = new ItemStack[46];
    private int inventoryState;
    private final ItemStack[] inventory = new ItemStack[46];
    private Vector3d position = Vector3d.ZERO;
    /** World border centre: where an opponent beyond tracking range is most likely heading. */
    private double centerX, centerZ;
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

    /**
     * Plain text with vanilla translation keys kept and their arguments appended, so assertions can match both
     * the message kind and its content, e.g. {@code multiplayer.disconnect.banned.reason release-ban}.
     */
    private static final PlainTextComponentSerializer PLAIN = PlainTextComponentSerializer.builder().flattener(
        ComponentFlattener.builder()
            .mapper(TextComponent.class, TextComponent::content)
            .complexMapper(TranslatableComponent.class, (translatable, out) -> {
                out.accept(Component.text(translatable.key()));
                for (var argument : translatable.arguments()) {
                    out.accept(Component.text(" "));
                    out.accept(argument.asComponent());
                }
            })
            .unknownMapper(component -> "")
            .build()).build();

    static String plain(Component text) {
        return text == null ? "" : PLAIN.serialize(text);
    }

    @Override public synchronized void packetReceived(Session source, Packet packet) {
        switch (packet) {
            case ClientboundRegistryDataPacket p -> {
                if (p.getRegistry().value().equals("dimension_type")) {
                    for (int i = 0; i < p.getEntries().size(); i++) {
                        var entry = p.getEntries().get(i);
                        int bottom = entry.getId().value().equals("overworld") ? -64 : 0;
                        if (entry.getData() instanceof NbtMap data) bottom = data.getInt("min_y", bottom);
                        dimensions.put(i, bottom);
                    }
                }
            }
            case ClientboundLevelChunkWithLightPacket p -> terrain.load(p);
            case ClientboundInitializeBorderPacket p -> { centerX = p.getNewCenterX(); centerZ = p.getNewCenterZ(); }
            case ClientboundSetBorderCenterPacket p -> { centerX = p.getNewCenterX(); centerZ = p.getNewCenterZ(); }
            case ClientboundForgetLevelChunkPacket p -> terrain.forget(p.getX(), p.getZ());
            case ClientboundBlockUpdatePacket p -> terrain.change(p.getEntry());
            case ClientboundSectionBlocksUpdatePacket p -> { for (var change : p.getEntries()) terrain.change(change); }
            case ClientboundLoginPacket p -> {
                terrain.dimension(dimensions.getOrDefault(p.getCommonPlayerSpawnInfo().getDimension(), -64));
                ownId = p.getEntityId();
                spectating = p.getCommonPlayerSpawnInfo().getGameMode() == GameMode.SPECTATOR;
            }
            case ClientboundRespawnPacket p -> {
                ready = false;
                players.clear();
                bodies.clear();
                terrain.dimension(dimensions.getOrDefault(p.getCommonPlayerSpawnInfo().getDimension(), -64));
                container = 0;
                spectating = p.getCommonPlayerSpawnInfo().getGameMode() == GameMode.SPECTATOR;
            }
            case ClientboundGameEventPacket p -> {
                if (p.getValue() instanceof GameMode mode) spectating = mode == GameMode.SPECTATOR;
            }
            case ClientboundSetEntityMotionPacket p -> {
                if (p.getEntityId() == ownId) knockback.receive(p.getMovement());
            }
            case ClientboundPlayerPositionPacket p -> {
                knockback.reset();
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
                if (waypoint != null) block(waypoint);
                waypoint = null;
                journal.add("position", position.toString());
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
            case ClientboundShowDialogGamePacket p -> p.getDialog().ifCustom(data -> {
                dialog = data;
                journal.add("dialog", String.valueOf(data.get("title")));
            });
            case ClientboundContainerSetContentPacket p -> {
                if (p.getContainerId() == 0) {
                    inventoryState = p.getStateId();
                    System.arraycopy(p.getItems(), 0, inventory, 0, Math.min(inventory.length, p.getItems().length));
                }
                if (p.getContainerId() == container) {
                    stateId = p.getStateId();
                    slots = p.getItems().clone();
                    if (container != 0 && slots.length >= 36)
                        System.arraycopy(slots, slots.length - 36, inventory, 9, 36);
                }
            }
            case ClientboundContainerSetSlotPacket p -> {
                if (p.getContainerId() == 0 && p.getSlot() >= 0 && p.getSlot() < inventory.length) {
                    inventoryState = p.getStateId();
                    inventory[p.getSlot()] = p.getItem();
                }
                if (p.getContainerId() == container && p.getSlot() >= 0 && p.getSlot() < slots.length) {
                    stateId = p.getStateId(); slots[p.getSlot()] = p.getItem();
                    if (container != 0 && p.getSlot() >= slots.length - 36)
                        inventory[9 + p.getSlot() - (slots.length - 36)] = p.getItem();
                }
            }
            case ClientboundSetPlayerInventoryPacket p -> {
                int slot = p.getSlot();
                if (slot >= 0 && slot < 36) inventory[slot < 9 ? slot + 36 : slot] = p.getContents();
            }
            case ClientboundContainerClosePacket p -> container = 0;
            case ClientboundAddEntityPacket p -> {
                if (p.getType() == EntityType.MANNEQUIN) {
                    bodies.put(p.getEntityId(), p.getUuid().toString());
                    journal.add("body-added", p.getUuid().toString());
                }
                if (p.getType() == EntityType.ARROW) journal.add("projectile", "arrow");
                if (p.getType() == EntityType.PLAYER) players.put(p.getEntityId(), Vector3d.from(p.getX(), p.getY(), p.getZ()));
            }
            case ClientboundRemoveEntitiesPacket p -> { for (int id : p.getEntityIds()) {
                players.remove(id);
                String body = bodies.remove(id);
                if (body != null) journal.add("body-removed", body);
            } }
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
            case ClientboundLevelParticlesPacket p -> journal.add("particle", p.getParticle().getType().name() + ":" + p.getAmount());
            case ClientboundUpdateMobEffectPacket p -> {
                if (p.getEntityId() == ownId) journal.add("effect", p.getEffect().name());
            }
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

    synchronized boolean followKnockback() { return knockback.follow(); }

    synchronized void tick() {
        if (!ready || !session.isConnected() || disconnect != null) return;
        var delta = knockback.step();
        if (delta.lengthSquared() > 0) move(delta.getX(), delta.getY(), delta.getZ(), false);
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
        if (nearest.isEmpty()) {
            // No opponent within entity tracking range (48 blocks): close in on the border centre.
            var center = Vector3d.from(centerX + .5, position.getY(), centerZ + .5);
            if (approach && Math.hypot(center.getX() - position.getX(), center.getZ() - position.getZ()) > 3) approach(center);
            return;
        }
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
        else if (approach) approach(target.getValue());
    }

    private void block(Vector3i cell) { blocked.put(cell, System.nanoTime() + 6_000_000_000L); }

    private void approach(Vector3d target) {
        var feet = position.toInt();
        long now = System.nanoTime();
        // Without client physics a correction loop can pin a bot in place. Hop out of it.
        if (position.distanceSquared(progressFrom) > .25) {
            progressFrom = position;
            progressSince = now;
        } else if (now - progressSince > 4_000_000_000L && hop == 0) {
            hop = HOP.length;
            progressSince = now;
            if (waypoint != null) block(waypoint);
            waypoint = null;
        }
        if (hop > 0) {
            move(0, HOP[HOP.length - hop--], 0, false);
            return;
        }
        if (waypoint == null || waypoint.toDouble().add(.5,0,.5).distanceSquared(position) < .04
            || now - waypointSince > 1_500_000_000L) {
            if (waypoint != null && now - waypointSince > 1_500_000_000L) block(waypoint);
            blocked.values().removeIf(until -> until < now);
            waypoint = terrain.waypoint(feet, target.toInt(), blocked.keySet());
            waypointSince = now;
        }
        if (bridging && waypoint.equals(feet) && now >= nextBridge && terrain.stand(feet)) {
            var delta = target.sub(position);
            boolean alongX = Math.abs(delta.getX()) >= Math.abs(delta.getZ());
            int dx = alongX ? (int)Math.signum(delta.getX()) : 0;
            int dz = alongX ? 0 : (int)Math.signum(delta.getZ());
            var support = feet.add(0,-1,0);
            if (terrain.block(support.add(dx,0,dz)) == 0) {
                for (int i = 36; i <= 44; i++) if (inventoryHas(i, 1)) {
                    send(new ServerboundSetCarriedItemPacket(i - 36));
                    Direction face = alongX ? (dx > 0 ? Direction.EAST : Direction.WEST) :
                        (dz > 0 ? Direction.SOUTH : Direction.NORTH);
                    send(new ServerboundUseItemOnPacket(support, face, Hand.MAIN_HAND,
                        .5f + dx*.5f, .5f, .5f + dz*.5f, false, false, ++sequence));
                    waypoint = null;
                    nextBridge = now + 250_000_000L;
                    return;
                }
            }
        }
        if (waypoint.equals(feet) && !terrain.stand(feet) && terrain.block(feet) >= 0) {
            move(0, -.20, 0, false);
            waypoint = null;
            return;
        }
        var d = waypoint.toDouble().add(.5,0,.5).sub(position);
        double length = Math.hypot(d.getX(), d.getZ());
        // Climb before crossing a lip, and walk over the lower cell's centre before dropping into it:
        // a diagonal move would clip the block being left and the server would send the bot back.
        boolean climb = d.getY() > .05, drop = d.getY() < -.05;
        double dy = climb ? Math.min(d.getY(), .38) : drop && length < .08 ? Math.max(d.getY(), -.28) : 0;
        double scale = climb || length < .01 ? 0 : Math.min(1, .21 / length);
        move(d.getX()*scale, dy, d.getZ()*scale, dy == 0 && !drop);
    }

    synchronized boolean spectator() { return spectating; }

    synchronized boolean slotMatches(int slot, String text) {
        if (!menuReady() || slot < 0 || slot >= slots.length || slots[slot] == null) return false;
        var patch = slots[slot].getDataComponentsPatch();
        if (patch == null) return false;
        var lines = new ArrayList<String>();
        lines.add(plain(patch.get(DataComponentTypes.CUSTOM_NAME)));
        lines.add(plain(patch.get(DataComponentTypes.ITEM_NAME)));
        for (var line : patch.getOrDefault(DataComponentTypes.LORE, List.of())) lines.add(plain(line));
        return lines.stream().anyMatch(s -> s.contains(text));
    }

    synchronized void submit(Map<String, String> values) {
        if (dialog == null) throw new IllegalStateException("Missing dialog");
        var action = dialog.getCompound("yes").getCompound("action");
        if (action.getString("id").isEmpty()) throw new IllegalStateException("Unsupported dialog: " + dialog);
        var payload = action.getCompound("additions").toBuilder();
        values.forEach(payload::putString);
        send(new ServerboundCustomClickActionPacket(Key.key(action.getString("id")), payload.build()));
        dialog = null;
    }

    /**
     * Uses the nearest chest once it is within reach. Until then, drops to the ground (an opened SkyWars cage leaves
     * the client hovering, since it has no gravity) and walks towards it. Returns whether the chest was used.
     */
    synchronized boolean canPlaceOnFloor(int dx, int dz) {
        var target = position.toInt().add(dx, 0, dz);
        return terrain.block(target) == 0 && terrain.block(target.add(0, -1, 0)) > 0;
    }

    synchronized Vector3i placeOnFloor(int slot, int dx, int dz) {
        if (slot < 0 || slot > 8 || Math.abs(dx) + Math.abs(dz) != 1)
            throw new IllegalArgumentException("Expected a hotbar slot and an adjacent floor tile");
        var target = position.toInt().add(dx, 0, dz);
        send(new ServerboundSetCarriedItemPacket(slot));
        send(new ServerboundUseItemOnPacket(target.add(0, -1, 0), Direction.UP, Hand.MAIN_HAND,
            .5f, 1, .5f, false, false, ++sequence));
        return target;
    }

    synchronized boolean hasBlock(Vector3i cell) {
        return terrain.block(cell) > 0;
    }

    synchronized boolean openChest() {
        if (!ready) return false;
        var chest = terrain.chest(position, 8);
        if (chest != null && chest.toDouble().add(.5, .5, .5).distanceSquared(position.add(0, 1.62, 0)) < 4.3 * 4.3) {
            send(new ServerboundUseItemOnPacket(chest, Direction.UP, Hand.MAIN_HAND, .5f, 1, .5f, false, false, ++sequence));
            return true;
        }
        if (!fall() && chest != null) approach(chest.toDouble().add(.5, 0, .5));
        return false;
    }

    /** Moves one tick's worth of fall towards the ground below. Returns false when already supported. */
    private boolean fall() {
        double above = position.getY() - Math.floor(position.getY());
        var below = position.toInt().add(0, -1, 0);
        if (above > .001) move(0, -Math.min(.28, above), 0, above <= .28 && !terrain.clear(below));
        else if (terrain.block(below) >= 0 && terrain.clear(below)) move(0, -.28, 0, false);
        else return false;
        return true;
    }

    synchronized boolean hasCarried(int item) {
        for (int i = 9; i <= 44; i++) if (inventoryHas(i, item)) return true;
        return false;
    }

    synchronized void startBridging() { bridging = true; }

    synchronized void loot(int wanted) {
        if (!menuReady()) throw new IllegalStateException("Chest not synchronized");
        for (int i = 0; i < slots.length - 36; i++) {
            if (slots[i] != null && (wanted < 0 || slots[i].getId() == wanted)) {
                send(new ServerboundContainerClickPacket(container, stateId, i, ContainerActionType.SHIFT_CLICK_ITEM,
                    ShiftClickItemAction.LEFT_CLICK, null, Map.of()));
                return;
            }
        }
        throw new IllegalStateException("Chest empty");
    }

    synchronized void equip(int source) {
        if (inventory[source] == null) throw new IllegalStateException("Inventory slot empty: " + source);
        send(new ServerboundContainerClickPacket(0, inventoryState, source, ContainerActionType.SHIFT_CLICK_ITEM,
            ShiftClickItemAction.LEFT_CLICK, null, Map.of()));
    }

    synchronized boolean inventoryHas(int slot, int item) {
        return inventory[slot] != null && inventory[slot].getId() == item;
    }

    synchronized void release() {
        send(new ServerboundPlayerActionPacket(PlayerAction.RELEASE_USE_ITEM, Vector3i.ZERO, Direction.DOWN, ++sequence));
    }

    synchronized boolean dig(Vector3i block, PlayerAction action) {
        if (action == PlayerAction.START_DIGGING && terrain.block(block) <= 0) return false;
        send(new ServerboundPlayerActionPacket(action, block, Direction.UP, ++sequence));
        return true;
    }

    synchronized String combatEvidence() {
        double distance = players.values().stream().mapToDouble(position::distance).min().orElse(Double.NaN);
        return "%s pos=(%.1f, %.1f, %.1f), tracked=%d, nearest=%.1f, attacks=%d, hits received=%d".formatted(
            name, position.getX(), position.getY(), position.getZ(), players.size(), distance, swings, meleeHits);
    }

    synchronized void useBlock(Vector3i block, Direction face) {
        send(new ServerboundUseItemOnPacket(block, face, Hand.MAIN_HAND, .5f, .5f, .5f, false, false, ++sequence));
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
