package us.jcedeno.nexus.proxy;

import java.net.URI;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.function.BiFunction;

record ModerationSettings(boolean enabled, boolean failClosed, Duration ttl, String appealUrl,
                          byte[] ipKey, String staffToken) {
    static ModerationSettings parse(BiFunction<String, String, String> value) {
        boolean enabled = bool(value, "moderation-enabled", "false");
        boolean failClosed = bool(value, "moderation-fail-closed", "false");
        int seconds = Integer.parseInt(value.apply("moderation-cache-seconds", "5"));
        if (seconds < 1 || seconds > 30) throw new IllegalArgumentException("Moderation cache TTL must be 1 to 30 seconds");
        String appeal = value.apply("moderation-appeal-url", "");
        if (!appeal.isEmpty()) {
            URI uri = URI.create(appeal);
            if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException("Moderation appeal URL must be an HTTPS URL");
            }
        }
        byte[] key = Base64.getDecoder().decode(value.apply("moderation-ip-key", ""));
        if (key.length != 0 && key.length < 32) {
            throw new IllegalArgumentException("Moderation IP key must be at least 32 bytes, encoded as Base64");
        }
        return new ModerationSettings(enabled, failClosed, Duration.ofSeconds(seconds), appeal, key,
                value.apply("moderation-staff-token", ""));
    }

    boolean sameCredentials(ModerationSettings other) {
        return enabled == other.enabled && Arrays.equals(ipKey, other.ipKey) && staffToken.equals(other.staffToken);
    }

    private static boolean bool(BiFunction<String, String, String> value, String key, String fallback) {
        return switch (value.apply(key, fallback).toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("Invalid boolean for " + key);
        };
    }
}
