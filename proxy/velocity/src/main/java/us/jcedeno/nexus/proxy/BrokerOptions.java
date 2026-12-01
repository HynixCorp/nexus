package us.jcedeno.nexus.proxy;

import io.nats.client.Options;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.time.Duration;

/** Keeps role credentials out of endpoint URIs retained by jnats and its error listeners. */
final class BrokerOptions {
    static Options.Builder parse(String urls) {
        var endpoints = new ArrayList<String>();
        String credentials = null;
        try {
            for (String url : urls.split(",", -1)) {
                String endpoint = url.strip();
                var uri = new URI(endpoint.contains("://") ? endpoint : "nats://" + endpoint);
                if (uri.getHost() == null || uri.getQuery() != null || uri.getFragment() != null)
                    throw new IllegalArgumentException();
                if (uri.getRawUserInfo() != null) {
                    if (credentials != null && !credentials.equals(uri.getRawUserInfo()))
                        throw new IllegalArgumentException();
                    credentials = uri.getRawUserInfo();
                }
                endpoints.add(new URI(uri.getScheme(), null, uri.getHost(), uri.getPort(), uri.getPath(), null, null).toString());
            }
            var options = new Options.Builder().servers(endpoints.toArray(String[]::new))
                    .maxReconnects(-1).connectionTimeout(Duration.ofSeconds(1));
            if (credentials != null) {
                String[] parts = credentials.split(":", 2);
                String user = decode(parts[0]);
                if (parts.length == 2) options.userInfo(user, decode(parts[1]));
                else options.token(user.toCharArray());
            }
            return options;
        } catch (URISyntaxException | IllegalArgumentException invalid) {
            throw new IllegalArgumentException("Invalid NATS endpoint or inconsistent credentials");
        }
    }

    private static String decode(String s) {
        return java.net.URLDecoder.decode(s.replace("+", "%2B"), java.nio.charset.StandardCharsets.UTF_8);
    }

    private BrokerOptions() {}
}
