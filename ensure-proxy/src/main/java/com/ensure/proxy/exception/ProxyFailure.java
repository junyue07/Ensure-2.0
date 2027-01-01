package com.ensure.proxy.exception;

import com.ensure.proxy.context.ProxyResponse;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.timeout.ReadTimeoutException;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeoutException;

/** 只将预定义的错误文本返回客户端，禁止拼接底层异常或请求内容。 */
public final class ProxyFailure extends RuntimeException {
    public enum Error {
        TARGET(400, "Invalid request target or upgrade"),
        INVALID_INPUT(400, "Invalid request data"),
        UNAUTHORIZED(401, "Authentication required"),
        LOGIN_FAILED(401, "Login failed"),
        LOGIN_LIMIT(429, "Too many login attempts"),
        SESSION_LIMIT(503, "Session capacity exhausted"),
        CONTENT_TYPE(415, "Expected application/json"),
        NOT_FOUND(404, "Not found"),
        BLOCKED(403, "Access denied"),
        CUSTOMER_AUTH(401, "Session required"),
        CUSTOMER_DENIED(403, "Resource denied"),
        GRANT_AUTH(401, "Session invalid"),
        GRANT_DENIED(403, "Access denied"),
        GRANT_INVALID(502, "Invalid authorization response"),
        GRANT_SERVICE(503, "Authorization unavailable"),
        GRANT_TIMEOUT(504, "Authorization timed out"),
        BANNED(403, "Access denied"),
        RATE_LIMITED(429, "Too many requests"),
        METHOD(405, "Method not allowed"),
        REQUEST_SIZE(413, "Request body too large"),
        ENCODING(415, "Unsupported request encoding"),
        INTERNAL(500, "Internal proxy error"),
        UPSTREAM(502, "Bad gateway"),
        RESPONSE_SIZE(502, "Upstream body too large"),
        RESPONSE_PROCESSING(502, "Response processing failed"),
        UPSTREAM_ENCODING(502, "Unsupported upstream encoding"),
        TIMEOUT(504, "Gateway timeout");

        final int status;
        final String message;

        Error(int status, String message) {
            this.status = status;
            this.message = message;
        }
    }

    private final Error error;

    public ProxyFailure(Error error) {
        super(error.name());
        this.error = error;
    }

    public boolean accessDenied() {
        return error==Error.BLOCKED || error==Error.CUSTOMER_DENIED || error==Error.CUSTOMER_AUTH;
    }

    public static Throwable upstream(Throwable cause) {
        if (cause instanceof ProxyFailure) return cause;
        return new ProxyFailure(cause instanceof TimeoutException || cause instanceof ReadTimeoutException
                ? Error.TIMEOUT : Error.UPSTREAM);
    }

    public static ProxyResponse response(Throwable cause, String id) {
        Error e = cause instanceof ProxyFailure failure ? failure.error : Error.INTERNAL;
        String json = "{\"code\":\"%s\",\"message\":\"%s\",\"requestId\":\"%s\"}"
                .formatted(e.name(), e.message, id);
        return new ProxyResponse(e.status, new DefaultHttpHeaders().set("Content-Type", "application/json; charset=utf-8")
                .set("Cache-Control", "private, no-store"),
                json.getBytes(StandardCharsets.UTF_8), true);
    }
}
