package us.jcedeno.nexus.cosmetics;

import java.net.URI;
import org.bukkit.configuration.ConfigurationSection;

record Settings(double minimumTps, int viewDistance, int particlesPerPlayer, int particlesPerTick,
                int displaysPerPlayer, int displaysTotal, int displaySpawnsPerTick, int trackedProjectiles,
                int trailsPerPlayer, int frameTicks, int followTicks, int victoryTicks, int previewTicks,
                int refreshTicks, URI store) {
    static Settings read(ConfigurationSection config, String storeUrl) {
        double tps = config.getDouble("performance.minimum-tps", 17.5);
        if (!Double.isFinite(tps) || tps < 0 || tps > 20) {
            throw new IllegalArgumentException("performance.minimum-tps must be between 0 and 20");
        }
        return new Settings(tps,
            range(config, "performance.view-distance", 32, 4, 64),
            range(config, "performance.particles-per-player-per-tick", 36, 0, 128),
            range(config, "performance.particles-per-tick", 240, 0, 2048),
            range(config, "performance.displays-per-player", 2, 0, 4),
            range(config, "performance.displays-total", 24, 0, 100),
            range(config, "performance.display-spawns-per-tick", 3, 0, 10),
            range(config, "performance.tracked-projectiles", 96, 0, 256),
            range(config, "performance.projectiles-per-player", 8, 0, 24),
            range(config, "timing.effect-frame-ticks", 6, 2, 20),
            range(config, "timing.follow-ticks", 3, 1, 10),
            range(config, "timing.victory-frame-ticks", 12, 2, 60),
            range(config, "timing.preview-ticks", 48, 10, 100),
            range(config, "economy.refresh-seconds", 45, 10, 300) * 20,
            storeUri(storeUrl));
    }

    URI itemUrl(String id) {
        return store == null ? null : store.resolve("/store/product/" + id);
    }

    private static URI storeUri(String url) {
        if (url == null || url.isBlank()) return null;
        URI value = URI.create(url.strip());
        if (!"https".equalsIgnoreCase(value.getScheme()) || value.getHost() == null
            || value.getUserInfo() != null || value.getRawQuery() != null || value.getRawFragment() != null) {
            throw new IllegalArgumentException("store-base-url must be an HTTPS dashboard URL");
        }
        return value;
    }

    private static int range(ConfigurationSection config, String key, int fallback, int min, int max) {
        int value = config.getInt(key, fallback);
        if (value < min || value > max) throw new IllegalArgumentException("Out of range: " + key);
        return value;
    }
}
