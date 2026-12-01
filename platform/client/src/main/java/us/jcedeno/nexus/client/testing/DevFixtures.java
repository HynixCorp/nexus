package us.jcedeno.nexus.client.testing;

import com.google.protobuf.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import us.jcedeno.nexus.proto.v1.*;

final class DevFixtures {
    static final String OWNER = "553de588-77f3-4e79-a9da-e2fb2c221be7";
    static final String SECOND_PLAYER = "7257112e-7042-44d0-a374-a50c439208ed";
    static final String PLAY_DOMAIN = ".play.localhost";

    private DevFixtures() {}

    static List<Template> templates() {
        return List.of(
            template("survival-vanilla", "Vanilla Survival", "survival", "GRASS_BLOCK", 12)
                .addOptions(option("wakeOnPing", "Wake on ping", "bool", "true"))
                .addOptions(option("difficulty", "Difficulty", "enum", "normal").addAllChoices(List.of("easy", "normal", "hard")))
                .build(),
            template("uhc-custom", "UHC", "uhc", "GOLDEN_APPLE", 64)
                .addOptions(option("teams.size", "Team size", "int", "2").setMin(1).setMax(4))
                .addOptions(option("uhc.scenarios", "Scenarios", "multi_enum", "cutclean").addAllChoices(List.of("cutclean", "timber")))
                .build(),
            template("meetup-custom", "UHC Meetup", "meetup", "GOLDEN_CARROT", 24).build(),
            template("hungergames-custom", "Hunger Games", "hungergames", "CHEST", 24).build(),
            template("skywars-custom", "SkyWars", "skywars", "ENDER_PEARL", 16).build(),
            template("fightclub-custom", "FightClub", "fightclub", "IRON_SWORD", 12).build());
    }

    static List<Server> servers() {
        return List.of(
            server("lobby-dev", "Development Lobby", "lobby", ServerKind.SERVER_KIND_LOBBY, ServerPhase.SERVER_PHASE_READY, 4, 60, 25565)
                .setFleet("lobby").build(),
            server("oakwood", "Oakwood SMP", "survival", ServerKind.SERVER_KIND_PERSISTENT, ServerPhase.SERVER_PHASE_READY, 5, 12, 25566)
                .setOwnerUuid(OWNER).addTags("survival").build(),
            server("mossy-hollow", "Mossy Hollow", "survival", ServerKind.SERVER_KIND_PERSISTENT, ServerPhase.SERVER_PHASE_HIBERNATED, 0, 12, 25567)
                .setOwnerUuid(OWNER).putSettings("wakeOnPing", "true").build(),
            server("redstone-workshop", "Redstone Workshop", "survival", ServerKind.SERVER_KIND_PERSISTENT, ServerPhase.SERVER_PHASE_STARTING, 0, 12, 25568)
                .setOwnerUuid(OWNER).setVisibility(Visibility.VISIBILITY_UNLISTED).build(),
            server("skywars-dev", "SkyWars Solo", "skywars", ServerKind.SERVER_KIND_MINIGAME, ServerPhase.SERVER_PHASE_READY, 6, 16, 25569)
                .setFleet("skywars-solo").setGameState(GameState.GAME_STATE_WAITING).build(),
            server("uhc-dev", "Sunday UHC", "uhc", ServerKind.SERVER_KIND_CUSTOM_GAME, ServerPhase.SERVER_PHASE_READY, 14, 24, 25570)
                .setOwnerUuid(OWNER).setGameState(GameState.GAME_STATE_IN_GAME).build());
    }

    static List<PlayerStats> stats() {
        return List.of(stats(OWNER, "uhc", 12, 38), stats(SECOND_PLAYER, "uhc", 9, 45),
            stats(OWNER, "skywars", 4, 16), stats(SECOND_PLAYER, "skywars", 8, 32));
    }

    static String profileName(String uuid) {
        return switch (uuid) {
            case OWNER -> "Oakkeeper";
            case SECOND_PLAYER -> "Summit";
            default -> "";
        };
    }

    private static PlayerStats stats(String uuid, String game, long wins, long kills) {
        return PlayerStats.newBuilder().setUuid(uuid).setGameType(game)
            .addStats(StatEntry.newBuilder().setKey("wins").setValue(wins))
            .addStats(StatEntry.newBuilder().setKey("kills").setValue(kills)).build();
    }

    static List<QueueStatus> queues() {
        return List.of(queue("uhc", "duos", 5, 14, 0), queue("meetup", "solo", 3, 16, 1),
            queue("hungergames", "solo", 4, 20, 1), queue("skywars", "solo", 2, 12, 1),
            queue("fightclub", "solo", 0, 7, 1));
    }

    static Optional<ServerHeartbeatEvent> heartbeat(Server server) {
        if (!server.hasAddress()) return Optional.empty();
        int openSlots = server.getGameState() == GameState.GAME_STATE_IN_GAME
            ? 0 : server.getMaxPlayers() - server.getOnlinePlayers();
        InstanceHeartbeat.Builder heartbeat = InstanceHeartbeat.newBuilder()
            .setMaxPlayers(server.getMaxPlayers()).setGameState(server.getGameState())
            .setTps(20).setMspt(12.5).setOpenSlots(openSlots);
        for (int i = 0; i < server.getOnlinePlayers(); i++) {
            var uuid = java.util.UUID.nameUUIDFromBytes((server.getId() + ":" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            heartbeat.addPlayers(PlayerRef.newBuilder().setUuid(uuid.toString()).setName("DevPlayer" + (i + 1)));
        }
        return Optional.of(ServerHeartbeatEvent.newBuilder().setServerId(server.getId())
            .setKind(server.getKind()).setGameType(server.getGameType()).setFleet(server.getFleet()).setRegion(server.getRegion())
            .setAddress(server.getAddress()).setAt(now()).setHeartbeat(heartbeat).build());
    }

    static Timestamp now() {
        Instant now = Instant.now();
        return Timestamp.newBuilder().setSeconds(now.getEpochSecond()).setNanos(now.getNano()).build();
    }

    private static Template.Builder template(String id, String name, String game, String icon, int players) {
        boolean survival = game.equals("survival");
        return Template.newBuilder().setId(id).setDisplayName(name).setGameType(game).setIcon(icon)
            .setKind(survival ? ServerKind.SERVER_KIND_PERSISTENT : ServerKind.SERVER_KIND_CUSTOM_GAME)
            .setDescription(survival ? "Build a persistent world with friends." : "Host a private " + name + " match.")
            .setDefaultMaxPlayers(players).setDefaultResources(Resources.newBuilder().setMemoryMb(2048).setCpuMillis(1000))
            .setRequiredPlan("free").setPlayerCreatable(true);
    }

    private static TemplateOption.Builder option(String key, String label, String type, String value) {
        return TemplateOption.newBuilder().setKey(key).setDisplayName(label).setType(type).setDefaultValue(value);
    }

    private static Server.Builder server(String id, String name, String game, ServerKind kind, ServerPhase phase, int online, int max, int port) {
        Server.Builder builder = Server.newBuilder().setId(id).setSlug(id).setDisplayName(name).setGameType(game)
            .setKind(kind).setPhase(phase).setVisibility(Visibility.VISIBILITY_PUBLIC).setRegion("dev")
            .setDescription("Local development fixture").addHostnames(id + PLAY_DOMAIN)
            .setCreatedAt(now()).setLastActiveAt(now()).setOnlinePlayers(online).setMaxPlayers(max);
        templates().stream().filter(template -> template.getGameType().equals(game)).findFirst()
            .ifPresent(template -> builder.setTemplateId(template.getId()).setResources(template.getDefaultResources()));
        if (phase == ServerPhase.SERVER_PHASE_READY) builder.setAddress(Address.newBuilder().setHost("127.0.0.1").setPort(port));
        return builder;
    }

    private static QueueStatus queue(String game, String mode, int queued, int playing, int open) {
        return QueueStatus.newBuilder().setGameType(game).setMode(mode).setPlayersQueued(queued)
            .setPlayersInGame(playing).setOpenServers(open).build();
    }
}
