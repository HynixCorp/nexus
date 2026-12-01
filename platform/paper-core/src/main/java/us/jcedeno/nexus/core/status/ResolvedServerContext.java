package us.jcedeno.nexus.core.status;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.util.JsonFormat;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.logging.Logger;
import us.jcedeno.nexus.proto.v1.ServerIdentity;
import us.jcedeno.nexus.proto.v1.ServerKind;

/** An immutable snapshot of the running server's startup identity. */
public record ResolvedServerContext(
    String serverId, ServerKind kind, String gameType, String templateId, String region,
    int maxPlayers, Optional<String> ownerUuid, String displayName, Map<String, String> settings
) implements ServerContext {
    /** Copies user settings to preserve the snapshot's immutability. */
    public ResolvedServerContext {
        settings = Map.copyOf(settings);
    }

    /** Resolves each identity field, giving explicitly provided agent values the highest precedence. */
    public static ResolvedServerContext resolve(
        ServerIdentity identity, Map<String, String> env, Properties properties, int serverCapacity, Logger logger
    ) {
        String game = first(identity.getGameType(), env.get("NEXUS_GAME_TYPE"), properties.getProperty("nexus.gameType"), "lobby");
        ServerKind kind = validKind(identity.getKind()).or(() -> parseKind(env.get("NEXUS_SERVER_KIND")))
            .or(() -> parseKind(properties.getProperty("nexus.kind"))).orElseGet(() -> switch (game) {
                case "lobby" -> ServerKind.SERVER_KIND_LOBBY;
                case "limbo" -> ServerKind.SERVER_KIND_LIMBO;
                case "survival" -> ServerKind.SERVER_KIND_PERSISTENT;
                default -> ServerKind.SERVER_KIND_MINIGAME;
            });
        String id = first(identity.getServerId(), env.get("NEXUS_SERVER_ID"), properties.getProperty("nexus.serverId"), "local-dev");
        String owner = first(identity.getOwnerUuid(), env.get("NEXUS_OWNER_UUID"), properties.getProperty("nexus.ownerUuid"), "");
        Map<String, String> settings = new HashMap<>(parseSettings(properties.getProperty("nexus.settings"), "nexus.settings", logger));
        settings.putAll(parseSettings(env.get("NEXUS_SETTINGS"), "NEXUS_SETTINGS", logger));
        settings.putAll(identity.getSettingsMap());
        return new ResolvedServerContext(id, kind, game,
            first(identity.getTemplateId(), env.get("NEXUS_TEMPLATE"), properties.getProperty("nexus.template"), game),
            first(identity.getRegion(), env.get("NEXUS_REGION"), properties.getProperty("nexus.region"), "dev"),
            positive(identity.getMaxPlayers(), positive(env.get("NEXUS_MAX_PLAYERS"),
                positive(properties.getProperty("nexus.maxPlayers"), Math.max(1, serverCapacity)))),
            owner.isEmpty() ? Optional.empty() : Optional.of(owner),
            first(identity.getDisplayName(), env.get("NEXUS_DISPLAY_NAME"), properties.getProperty("nexus.displayName"), id), settings);
    }

    private static String first(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) return value.strip();
        }
        return "";
    }

    private static Optional<ServerKind> parseKind(String raw) {
        if (raw == null || raw.isBlank()) return Optional.empty();
        String kind = raw.strip().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return validKind(ServerKind.valueOf(kind.startsWith("SERVER_KIND_") ? kind : "SERVER_KIND_" + kind));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    private static Optional<ServerKind> validKind(ServerKind kind) {
        return kind == ServerKind.SERVER_KIND_UNSPECIFIED || kind == ServerKind.UNRECOGNIZED ? Optional.empty() : Optional.of(kind);
    }

    private static int positive(String value, int fallback) {
        try {
            return positive(Integer.parseInt(value), fallback);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static int positive(int value, int fallback) {
        return value > 0 ? value : fallback;
    }

    private static Map<String, String> parseSettings(String json, String source, Logger logger) {
        if (json == null || json.isBlank()) return Map.of();
        try {
            Struct.Builder object = Struct.newBuilder();
            JsonFormat.parser().merge(json, object);
            Map<String, String> result = new HashMap<>();
            for (var entry : object.getFieldsMap().entrySet()) {
                Value value = entry.getValue();
                String text = switch (value.getKindCase()) {
                    case STRING_VALUE -> value.getStringValue();
                    case NUMBER_VALUE -> java.math.BigDecimal.valueOf(value.getNumberValue()).stripTrailingZeros().toPlainString();
                    default -> JsonFormat.printer().omittingInsignificantWhitespace().print(value);
                };
                result.put(entry.getKey(), text);
            }
            return result;
        } catch (InvalidProtocolBufferException | NumberFormatException e) {
            logger.warning("Invalid settings JSON in " + source);
            return Map.of();
        }
    }
}
