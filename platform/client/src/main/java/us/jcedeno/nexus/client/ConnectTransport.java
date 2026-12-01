package us.jcedeno.nexus.client;

import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.google.protobuf.util.JsonFormat;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Asynchronous unary Connect transport using unframed binary protobuf over HTTP. */
public final class ConnectTransport implements AutoCloseable {
    private static final int ATTEMPTS = 3;
    private static final String PROTO = "application/proto";
    private final URI baseUrl;
    private final String token;
    private final Duration timeout;
    private final HttpClient http;
    private volatile boolean closed;

    /** Creates a transport whose timeout covers all attempts and response body reads. */
    public ConnectTransport(URI baseUrl, String token, Duration timeout) {
        Objects.requireNonNull(baseUrl);
        if ((!"http".equalsIgnoreCase(baseUrl.getScheme()) && !"https".equalsIgnoreCase(baseUrl.getScheme()))
            || baseUrl.getHost() == null || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null
            || baseUrl.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Expected an HTTP(S) service base URL");
        }
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("RPC timeout must be positive and at most one day");
        }
        this.baseUrl = baseUrl;
        this.token = token == null ? "" : token;
        this.timeout = timeout;
        this.http = HttpClient.newBuilder().connectTimeout(timeout.dividedBy(2).isZero() ? timeout : timeout.dividedBy(2))
            .version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER).build();
    }

    /** Calls the given service and method in the nexus.v1 package. */
    public <T extends MessageLite> CompletableFuture<T> call(
        String service, String method, MessageLite body, Parser<T> parser, boolean idempotent
    ) {
        return call(service, method, body, parser, idempotent, timeout);
    }

    <T extends MessageLite> CompletableFuture<T> call(
        String service, String method, MessageLite body, Parser<T> parser, boolean idempotent, Duration callTimeout
    ) {
        if (!service.matches("[a-zA-Z][a-zA-Z0-9]*") || !method.matches("[a-zA-Z][a-zA-Z0-9]*")) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Invalid Connect RPC name"));
        }
        URI endpoint = URI.create(baseUrl.toASCIIString().replaceAll("/+$", "") + "/nexus.v1." + service + "/" + method);
        CompletableFuture<T> result = new CompletableFuture<>();
        attempt(endpoint, body.toByteArray(), parser, idempotent, System.nanoTime() + callTimeout.toNanos(), 1, result);
        return result;
    }

    private <T extends MessageLite> void attempt(
        URI endpoint, byte[] body, Parser<T> parser, boolean idempotent, long deadline, int attempt, CompletableFuture<T> result
    ) {
        if (result.isDone()) return;
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            result.completeExceptionally(new NexusRpcException("deadline_exceeded", "RPC deadline exceeded"));
            return;
        }
        if (closed) {
            result.completeExceptionally(new NexusRpcException("unavailable", "RPC transport is closed"));
            return;
        }

        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint).timeout(Duration.ofNanos(remaining))
            .header("Content-Type", PROTO).header("Accept", PROTO)
            .header("Connect-Protocol-Version", "1")
            .header("Connect-Timeout-Ms", Long.toString(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining + 999_999))))
            .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        CompletableFuture<HttpResponse<byte[]>> exchange;
        try {
            if (!token.isBlank()) builder.header("Authorization", "Bearer " + token);
            exchange = http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofByteArray());
        } catch (RuntimeException e) {
            result.completeExceptionally(rpcError(e));
            return;
        }
        result.whenComplete((value, failure) -> {
            if (result.isCancelled()) exchange.cancel(true);
        });
        CompletableFuture<HttpResponse<byte[]>> response = exchange.copy().orTimeout(remaining, TimeUnit.NANOSECONDS);
        response.thenApply(value -> decode(value, parser)).whenComplete((value, failure) -> {
            if (failure == null) {
                result.complete(value);
                return;
            }
            Throwable cause = failure instanceof CompletionException ? failure.getCause() : failure;
            if (cause instanceof TimeoutException) exchange.cancel(true);
            if (result.isDone()) return;
            NexusRpcException error = rpcError(cause);
            long backoff = ThreadLocalRandom.current().nextLong(25, 75) << (attempt - 1);
            boolean beforeSend = cause instanceof HttpConnectTimeoutException || cause instanceof ConnectException;
            if (attempt < ATTEMPTS && (beforeSend || (idempotent && retryable(error)))
                && deadline - System.nanoTime() > TimeUnit.MILLISECONDS.toNanos(backoff)) {
                CompletableFuture.delayedExecutor(backoff, TimeUnit.MILLISECONDS).execute(
                    () -> attempt(endpoint, body, parser, idempotent, deadline, attempt + 1, result));
            } else {
                result.completeExceptionally(error);
            }
        });
    }

    private static boolean retryable(NexusRpcException error) {
        return switch (error.code()) {
            case "unavailable", "deadline_exceeded", "resource_exhausted", "aborted" -> true;
            default -> false;
        };
    }

    private static <T extends MessageLite> T decode(HttpResponse<byte[]> response, Parser<T> parser) {
        int status = response.statusCode();
        if (status != 200) throw decodeError(status, response.body());
        String mediaType = response.headers().firstValue("Content-Type").orElse("").split(";", 2)[0].strip();
        if (!PROTO.equals(mediaType.toLowerCase(Locale.ROOT))) {
            throw new NexusRpcException("internal", "Expected a binary protobuf RPC response", status, null);
        }
        try {
            return parser.parseFrom(response.body());
        } catch (InvalidProtocolBufferException e) {
            throw new NexusRpcException("internal", "Malformed protobuf RPC response", status, e);
        }
    }

    private static NexusRpcException decodeError(int status, byte[] body) {
        String code = switch (status) {
            case 400 -> "internal";
            case 401 -> "unauthenticated";
            case 403 -> "permission_denied";
            case 404 -> "unimplemented";
            case 429, 502, 503, 504 -> "unavailable";
            default -> "unknown";
        };
        String message = "RPC returned HTTP " + status;
        try {
            Struct.Builder error = Struct.newBuilder();
            JsonFormat.parser().merge(new String(body, StandardCharsets.UTF_8), error);
            Value errorCode = error.getFieldsOrDefault("code", Value.getDefaultInstance());
            Value errorMessage = error.getFieldsOrDefault("message", Value.getDefaultInstance());
            if (errorCode.hasStringValue() && !errorCode.getStringValue().isEmpty()) {
                code = errorCode.getStringValue();
                if (errorMessage.hasStringValue() && !errorMessage.getStringValue().isEmpty()) {
                    message = errorMessage.getStringValue();
                }
            }
        } catch (InvalidProtocolBufferException ignored) {
            // Intermediaries may return HTML or an empty response.
        }
        return new NexusRpcException(code, message, status, null);
    }

    private static NexusRpcException rpcError(Throwable cause) {
        return switch (cause) {
            case NexusRpcException error -> error;
            case HttpTimeoutException ignored -> new NexusRpcException("deadline_exceeded", "RPC deadline exceeded", 0, cause);
            case TimeoutException ignored -> new NexusRpcException("deadline_exceeded", "RPC deadline exceeded", 0, cause);
            case IOException ignored -> new NexusRpcException("unavailable", "Could not reach RPC endpoint", 0, cause);
            default -> new NexusRpcException("internal", "RPC transport failed", 0, cause);
        };
    }

    @Override
    public void close() {
        closed = true;
        http.shutdownNow();
    }
}
