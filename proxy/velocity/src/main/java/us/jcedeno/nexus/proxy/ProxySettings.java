package us.jcedeno.nexus.proxy;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.spongepowered.configurate.ConfigurationNode;
import org.spongepowered.configurate.yaml.YamlConfigurationLoader;

/** Configuration snapshot. A failed reload leaves the previous snapshot active. */
record ProxySettings(String id, URI api, String token, String nats, List<String> domains, String fleet,
                     String game, int softCapacity, Duration reconcile, Duration refresh, Duration pingTtl,
                     Duration loginTtl, Duration wakeTimeout, Duration estimate, String bind, int port, ModerationSettings moderation,
                     boolean rolesEnabled, Duration rolesRefresh) {
    @Override public String toString() { return "ProxySettings[id=" + id + "]"; }

    Set<String> defaultHosts() { return Set.copyOf(domains); }

    static Path install(Path dir, String name) throws IOException {
        Path dest = dir.resolve(name);
        Files.createDirectories(dest.getParent());
        if (Files.notExists(dest)) {
            try (var in = ProxySettings.class.getResourceAsStream("/" + name)) {
                Files.copy(java.util.Objects.requireNonNull(in, name), dest);
            }
        }
        return dest;
    }

    static ProxySettings load(Path dir, Map<String, String> env) throws IOException {
        var config = YamlConfigurationLoader.builder().path(install(dir, "config.yml")).build().load();
        return parse(config, env);
    }

    static ProxySettings parse(ConfigurationNode node, Map<String, String> env) {
        java.util.function.BiFunction<String, String, String> value = (key, fallback) ->
                env.getOrDefault("NEXUS_" + key.toUpperCase(java.util.Locale.ROOT).replace('-', '_'),
                        node.node(key).getString(fallback)).strip();
        java.util.function.BiFunction<String, String, Duration> seconds = (key, fallback) ->
                Duration.ofSeconds(positive(key, value.apply(key, fallback)));
        var domains = new LinkedHashSet<String>();
        String hosts = value.apply("play-domains", env.getOrDefault("NEXUS_PLAY_DOMAIN", "play.localhost"));
        if (!env.containsKey("NEXUS_PLAY_DOMAINS") && env.containsKey("NEXUS_PLAY_DOMAIN")) hosts = env.get("NEXUS_PLAY_DOMAIN");
        Arrays.stream(hosts.split(",", -1)).map(HostRouting::normalize).forEach(host -> {
            if (HostRouting.dedicated(host, Set.of()).isEmpty()) throw new IllegalArgumentException("Invalid play-domains");
            domains.add(host);
        });
        Duration refresh = seconds.apply("location-refresh-seconds", "20");
        if (refresh.toSeconds() >= 60) throw new IllegalArgumentException("location-refresh-seconds must be below KV TTL (60)");
        int port = Integer.parseInt(value.apply("metrics-port", "9090"));
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid metrics-port");
        boolean rolesEnabled = switch (value.apply("roles-enabled", "true").toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid boolean for roles-enabled");
        };
        Duration rolesRefresh = seconds.apply("roles-refresh-seconds", "60");
        if (rolesRefresh.toSeconds() < 5 || rolesRefresh.toSeconds() > 3600) {
            throw new IllegalArgumentException("roles-refresh-seconds must be 5 to 3600");
        }
        String id = value.apply("proxy-id", "");
        if (id.isBlank()) id = env.getOrDefault("HOSTNAME", "velocity");
        return new ProxySettings(id, URI.create(value.apply("controlplane-url", "http://127.0.0.1:8080")),
                value.apply("token", ""), value.apply("nats-url", "nats://127.0.0.1:4222"), List.copyOf(domains),
                value.apply("lobby-fleet", "lobby"), value.apply("lobby-game", "lobby"),
                positive("soft-capacity", value.apply("soft-capacity", "80")), seconds.apply("reconcile-seconds", "30"),
                refresh, seconds.apply("ping-cache-seconds", "5"), seconds.apply("login-cache-seconds", "2"),
                seconds.apply("wake-timeout-seconds", "120"), seconds.apply("wake-estimate-seconds", "30"),
                value.apply("metrics-bind", "0.0.0.0"), port, ModerationSettings.parse(value), rolesEnabled, rolesRefresh);
    }

    private static int positive(String name, String value) {
        int parsed = Integer.parseInt(value);
        if (parsed <= 0) throw new IllegalArgumentException(name + " must be positive");
        return parsed;
    }
}
