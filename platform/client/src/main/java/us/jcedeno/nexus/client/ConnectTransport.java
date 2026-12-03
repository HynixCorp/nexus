package us.jcedeno.nexus.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.protobuf.MessageLite;
import com.google.protobuf.Parser;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Asynchronous unary Connect transport using unframed binary protobuf over HTTP. */
public final class ConnectTransport implements AutoCloseable {
    static final int DEFAULT_MAX_RESPONSE_BYTES = 8 * 1024 * 1024;
    private static final int ATTEMPTS = 3;
    private static final String PROTO = "application/proto";
    private final URI baseUrl;
    private final String token;
    private final Duration timeout;
    private final int maxResponseBytes;
    // One permit covers serialization, the exchange, and all backoff attempts.
    private final Semaphore requests;
    private final ThreadPoolExecutor io;
    private final HttpClient http;
    private volatile boolean closed;

    /** Creates a transport with an 8 MiB response limit and a timeout covering all attempts and body reads. */
    public ConnectTransport(URI baseUrl, String token, Duration timeout) {
        this(baseUrl, token, timeout, DEFAULT_MAX_RESPONSE_BYTES);
    }

    /** Creates a transport with a positive byte limit for both successful and error responses. */
    public ConnectTransport(URI baseUrl, String token, Duration timeout, int maxResponseBytes) {
        this(baseUrl, token, timeout, maxResponseBytes, 1024);
    }

    ConnectTransport(URI baseUrl, String token, Duration timeout, int maxResponseBytes, int maxRequests) {
        Objects.requireNonNull(baseUrl);
        if ((!"http".equalsIgnoreCase(baseUrl.getScheme()) && !"https".equalsIgnoreCase(baseUrl.getScheme()))
            || baseUrl.getHost() == null || baseUrl.getRawQuery() != null || baseUrl.getRawFragment() != null
            || baseUrl.getRawUserInfo() != null) {
            throw new IllegalArgumentException("Expected an HTTP(S) service base URL");
        }
        if (timeout.isNegative() || timeout.isZero() || timeout.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("RPC timeout must be positive and at most one day");
        }
        if (maxResponseBytes <= 0) throw new IllegalArgumentException("RPC response limit must be positive");
        this.baseUrl = baseUrl;
        this.token = token == null ? "" : token;
        this.timeout = timeout;
        this.maxResponseBytes = maxResponseBytes;
        this.requests = new Semaphore(maxRequests);
        this.io = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(maxRequests * 16),
            Thread.ofPlatform().daemon().name("nexus-connect-io-", 0).factory());
        io.allowCoreThreadTimeOut(true);
        this.http = HttpClient.newBuilder().executor(io).connectTimeout(timeout.dividedBy(2).isZero() ? timeout : timeout.dividedBy(2))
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
        if (!requests.tryAcquire()) {
            return CompletableFuture.failedFuture(new NexusRpcException("resource_exhausted", "Too many outstanding RPCs"));
        }
        result.whenComplete((value, error) -> requests.release());
        try {
            attempt(endpoint, body.toByteArray(), parser, idempotent, System.nanoTime() + callTimeout.toNanos(), 1, result);
        } catch (RuntimeException failure) {
            result.completeExceptionally(failure);
        }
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
            exchange = http.sendAsync(builder.build(), info -> {
                if (info.headers().firstValueAsLong("Content-Length").orElse(0) > maxResponseBytes) {
                    throw new ResponseTooLarge(info.statusCode(), maxResponseBytes);
                }
                return new LimitedResponseBody(info.statusCode(), maxResponseBytes);
            });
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
            if (!(cause instanceof ResponseTooLarge) && attempt < ATTEMPTS && (beforeSend || (idempotent && retryable(error)))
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
            var error = JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
            String errorCode = jsonString(error.get("code"));
            if (!errorCode.isEmpty()) {
                code = errorCode;
                String errorMessage = jsonString(error.get("message"));
                if (!errorMessage.isEmpty()) message = errorMessage;
            }
        } catch (JsonParseException | IllegalStateException ignored) {
            // Intermediaries may return HTML or an empty response.
        }
        return new NexusRpcException(code, message, status, null);
    }

    private static String jsonString(JsonElement element) {
        return element != null && element.isJsonPrimitive() && element.getAsJsonPrimitive().isString()
            ? element.getAsString() : "";
    }

    private static NexusRpcException rpcError(Throwable cause) {
        return switch (cause) {
            case NexusRpcException error -> error;
            case ResponseTooLarge overflow -> new NexusRpcException("resource_exhausted", overflow.getMessage(), overflow.status, overflow);
            case HttpTimeoutException ignored -> new NexusRpcException("deadline_exceeded", "RPC deadline exceeded", 0, cause);
            case TimeoutException ignored -> new NexusRpcException("deadline_exceeded", "RPC deadline exceeded", 0, cause);
            case IOException ignored -> new NexusRpcException("unavailable", "Could not reach RPC endpoint", 0, cause);
            default -> new NexusRpcException("internal", "RPC transport failed", 0, cause);
        };
    }

    private static final class LimitedResponseBody implements HttpResponse.BodySubscriber<byte[]> {
        private final HttpResponse.BodySubscriber<byte[]> body = HttpResponse.BodySubscribers.ofByteArray();
        private final int status;
        private final int limit;
        private int remaining;
        private Flow.Subscription subscription;

        private LimitedResponseBody(int status, int limit) {
            this.status = status;
            this.limit = limit;
            remaining = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body.getBody();
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            body.onSubscribe(subscription);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            for (ByteBuffer buffer : buffers) {
                remaining -= buffer.remaining();
                if (remaining < 0) {
                    overflow();
                    return;
                }
            }
            body.onNext(buffers);
        }

        @Override
        public void onError(Throwable failure) {
            body.onError(failure);
        }

        @Override
        public void onComplete() {
            body.onComplete();
        }

        private void overflow() {
            body.onError(new ResponseTooLarge(status, limit));
            subscription.cancel();
        }
    }

    private static final class ResponseTooLarge extends RuntimeException {
        private final int status;

        private ResponseTooLarge(int status, int limit) {
            super("RPC response exceeds " + limit + " bytes");
            this.status = status;
        }
    }

    @Override
    public void close() {
        closed = true;
        http.shutdownNow();
        io.shutdown();
    }
}
