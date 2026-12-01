package us.jcedeno.nexus.client;

import java.util.Objects;

/** A Connect RPC failure with the protocol's lowercase error code and server message. */
public final class NexusRpcException extends RuntimeException {
    private final String code;
    private final int httpStatus;

    /** Creates an RPC failure without an HTTP response. */
    public NexusRpcException(String code, String message) {
        this(code, message, 0, null);
    }

    /** Creates an RPC failure with its HTTP status, or zero when no response was received. */
    public NexusRpcException(String code, String message, int httpStatus, Throwable cause) {
        super(message, cause);
        this.code = Objects.requireNonNull(code);
        this.httpStatus = httpStatus;
    }

    /** Returns the Connect code, such as {@code not_found} or {@code unavailable}. */
    public String code() {
        return code;
    }

    /** Returns the HTTP status, or zero when unavailable. */
    public int httpStatus() {
        return httpStatus;
    }
}
