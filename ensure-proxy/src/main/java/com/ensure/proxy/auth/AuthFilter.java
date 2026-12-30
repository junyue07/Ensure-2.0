package com.ensure.proxy.auth;

import com.ensure.contracts.*;
import com.ensure.proxy.config.AuthConfig;
import com.ensure.proxy.context.*;
import com.ensure.proxy.exception.ProxyFailure;
import com.ensure.proxy.filter.RequestFilter;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.*;

import java.io.IOException;
import java.net.URLDecoder;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;
import static com.ensure.proxy.exception.ProxyFailure.Error.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 本地接口在转发前完成。登录正文和 Bearer 均不进入后续业务过滤器。 */
public final class AuthFilter implements RequestFilter, AutoCloseable {
    private static final Pattern BEARER = Pattern.compile("(?i:Bearer) ([a-zA-Z0-9_-]{43})");
    private static final Pattern TOKEN = Pattern.compile("[a-zA-Z0-9_-]{43}");
    private static final Pattern JSON_TYPE = Pattern.compile("(?i)application/json(?:\\s*;\\s*charset\\s*=\\s*(?:utf-8|\"utf-8\"))?");
    private static final JsonMapper JSON = new JsonMapper();
    private final AuthConfig config;
    private final AuthService sessions;
    private final Scheduler workers;
    private final Scheduler passwords;
    private final SecurityEventPublisher audit;

    private record Credentials(String username, String password) {
        @Override public String toString() { return "Credentials[redacted]"; }
    }

    public AuthFilter(AuthConfig config, Scheduler workers, SecurityEventPublisher audit) throws IOException {
        this.config = config;
        this.workers = workers;
        this.audit = audit;
        sessions = new AuthService(config, System::nanoTime);
        passwords = Schedulers.newBoundedElastic(2, 4, "auth-password");
    }

    public void reload() throws IOException { sessions.reload(); }
    public void cleanup() { sessions.cleanup(); }

    @Override public Mono<ProxyResponse> filter(ProxyExchange exchange, byte[] body) {
        return Mono.defer(() -> handle(exchange, body)).subscribeOn(workers);
    }

    private Mono<ProxyResponse> handle(ProxyExchange ex, byte[] body) {
        var headers = ex.requestHeaders;
        var values = headers.getAll("Authorization");
        headers.remove("Authorization").remove("Proxy-Authorization");
        int query = ex.rawUri.indexOf('?');
        String path = query < 0 ? ex.rawUri : ex.rawUri.substring(0, query);
        boolean local = path.startsWith("/auth/");
        // 本地网关只接受无歧义的业务路径，避免代理和上游采用不同解码或路径折叠规则。
        if (path.contains("%") || path.contains("\\") || path.contains("//") || path.contains(";")
                || path.contains("/.") || query >= 0 && (local || credentialQuery(ex.rawUri.substring(query + 1)))) {
            return error(ex, INVALID_INPUT);
        }
        var route = config.routes().get(path);
        if (!local && route == null) {
            if (path.equalsIgnoreCase("/auth") || path.regionMatches(true,0,"/auth/",0,6)
                    || path.regionMatches(true,0,"/api/",0,5)) return error(ex, NOT_FOUND);
            return Mono.empty();
        }
        boolean login = path.equals("/auth/login");
        boolean logout = path.equals("/auth/logout");
        if (local && !login && !logout && !path.equals("/auth/me")) return error(ex, NOT_FOUND);
        String method = login || logout ? "POST" : "GET";
        if (!method.equals(ex.method)) {
            var response = failure(ex, METHOD);
            response.headers().set("Allow", method);
            return Mono.just(response);
        }
        if (login) {
            if (!values.isEmpty()) return error(ex, INVALID_INPUT);
            var types = headers.getAll("Content-Type");
            if (types.size() != 1 || !JSON_TYPE.matcher(types.getFirst()).matches()) return error(ex, CONTENT_TYPE);
            if (!sessions.accept(ex.clientIp)) return error(ex, LOGIN_LIMIT);
            return Mono.fromCallable(() -> login(ex, body)).subscribeOn(passwords)
                    .onErrorResume(RejectedExecutionException.class, ignored -> error(ex, LOGIN_LIMIT));
        }
        if (body.length != 0) return error(ex, INVALID_INPUT);
        if (values.size() != 1) return error(ex, UNAUTHORIZED);
        var bearer = BEARER.matcher(values.getFirst());
        if (!bearer.matches()) return error(ex, UNAUTHORIZED);
        var user = sessions.authenticate(bearer.group(1), logout);
        if (user == null) return error(ex, UNAUTHORIZED);
        if (logout) return Mono.just(json(Map.of("loggedOut", true)));
        if (local) return Mono.just(json(user));
        if (!user.has("education.read") || route.scene() == AccessScene.EXPORT && !user.has("project.export")
                || route.scene() == AccessScene.EXTERNAL_SHARE && !user.has("project.share")) return error(ex, BLOCKED);
        ex.authenticate(user);
        // 受保护上游不接收客户端自报的身份或普通会话 Cookie。
        for (String name : List.of("Cookie","X-User-Id","X-Role","X-Roles","X-Permissions","X-Project-Member",
                "X-Project-Id","X-Published","X-Forwarded-User")) headers.remove(name);
        audit.publish(new SecurityEvent(UUID.randomUUID(), ex.requestId, null, null, RiskLevel.LOW,
                SecurityAction.PASS, Instant.now(), 0, SecurityEvent.Type.ACCESS_GRANTED, 0, 0, route.scene().name()));
        return Mono.empty();
    }

    private static boolean credentialQuery(String raw) {
        try {
            String decoded = URLDecoder.decode(raw, UTF_8);
            if (TOKEN.matcher(decoded).find() || decoded.contains("%")) return true;
            for (String part : decoded.split("[&;]")) {
                String name = part.split("=", 2)[0].toLowerCase(Locale.ROOT);
                if (Set.of("token","access_token","accesstoken","authorization","password").contains(name)) return true;
            }
            return false;
        } catch (IllegalArgumentException malformed) {
            return true;
        }
    }

    private ProxyResponse login(ProxyExchange ex, byte[] body) {
        Credentials input;
        try {
            input = AuthConfig.decode(body, Credentials.class);
        } catch (IOException | RuntimeException malformed) {
            return failure(ex, INVALID_INPUT);
        } finally {
            Arrays.fill(body, (byte)0);
        }
        if (input.username().isBlank() || input.username().length() > 64
                || input.password().isEmpty() || input.password().length() > 128) return failure(ex, INVALID_INPUT);
        try {
            var login = sessions.login(input.username(), input.password().toCharArray());
            return login == null ? failure(ex, LOGIN_FAILED) : json(login);
        } catch (AuthService.Capacity full) {
            return failure(ex, SESSION_LIMIT);
        }
    }

    private static ProxyResponse json(Object value) {
        try {
            return new ProxyResponse(200, new DefaultHttpHeaders()
                    .set("Content-Type","application/json; charset=utf-8").set("Cache-Control","private, no-store"),
                    JSON.writeValueAsBytes(value));
        } catch (IOException invalid) {
            throw new ProxyFailure(INTERNAL);
        }
    }

    private static ProxyResponse failure(ProxyExchange ex, ProxyFailure.Error error) {
        var response = ProxyFailure.response(new ProxyFailure(error), ex.requestId);
        if (error == UNAUTHORIZED) response.headers().set("WWW-Authenticate", "Bearer");
        if (error == LOGIN_LIMIT) response.headers().set("Retry-After", "60");
        return response;
    }

    private static Mono<ProxyResponse> error(ProxyExchange ex, ProxyFailure.Error error) {
        return Mono.just(failure(ex, error));
    }

    @Override public void close() {
        passwords.dispose();
        sessions.close();
    }
}
