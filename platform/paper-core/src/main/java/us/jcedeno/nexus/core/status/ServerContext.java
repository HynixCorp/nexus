package us.jcedeno.nexus.core.status;

import java.util.Map;
import java.util.Optional;
import us.jcedeno.nexus.proto.v1.ServerKind;

/**
 * Immutable identity of the running server. Populated from AgentLocalService.Identify, falling back to
 * NEXUS_* environment variables / system properties, then dev defaults (standalone mode).
 */
public interface ServerContext {
    String serverId();
    ServerKind kind();
    /** "lobby", "uhc", "meetup", "hungergames", "skywars", "fightclub", "survival", ... */
    String gameType();
    String templateId();
    String region();
    int maxPlayers();
    Optional<String> ownerUuid();
    String displayName();
    /** Settings chosen at creation time (e.g. "uhc.scenarios" = "cutclean,timber"). */
    Map<String, String> settings();

    default Optional<String> setting(String key) {
        return Optional.ofNullable(settings().get(key));
    }

    default int intSetting(String key, int def) {
        try {
            return setting(key).map(Integer::parseInt).orElse(def);
        } catch (NumberFormatException e) {
            return def;
        }
    }

    default boolean boolSetting(String key, boolean def) {
        return setting(key).map(Boolean::parseBoolean).orElse(def);
    }
}
