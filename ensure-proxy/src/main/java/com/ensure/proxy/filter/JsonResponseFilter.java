package com.ensure.proxy.filter;

import com.ensure.engine.FieldProcessor;
import com.ensure.engine.SecurityRequestContext;
import com.ensure.engine.masking.PolicyBasedFieldProcessor;
import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.config.AuthConfig;
import com.ensure.proxy.auth.RecordAuthorization;
import com.ensure.proxy.config.ResponsePolicy;
import com.ensure.proxy.context.ProxyExchange;
import com.ensure.proxy.context.ProxyResponse;
import com.ensure.proxy.exception.ProxyFailure;
import com.ensure.proxy.handler.HttpMessage;
import com.ensure.proxy.config.ProtectionPath;
import com.fasterxml.jackson.databind.json.JsonMapper;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.regex.Pattern;

import static com.ensure.proxy.exception.ProxyFailure.Error.*;

public final class JsonResponseFilter implements ResponseFilter {
    private static final Pattern JSON = Pattern.compile(
            "application/(?:[a-z0-9!#$&^_.+-]+\\+)?json(?:\\s*;\\s*charset\\s*=\\s*(?:utf-8|\"utf-8\"))?",
            Pattern.CASE_INSENSITIVE);
    private final ResponsePolicy policy;
    private final AuthConfig auth;
    private final int limit;
    private final FieldProcessor processor;
    private final Scheduler workers;
    private final JsonMapper mapper;
    private final Map<String, List<ProtectionPath>> routes;

    public JsonResponseFilter(ProxyConfig config, FieldProcessor processor, Scheduler workers) {
        policy = config.responsePolicy();
        auth = config.auth();
        if (auth != null && !(processor instanceof PolicyBasedFieldProcessor)) {
            throw new IllegalArgumentException("认证路由必须使用授权脱敏处理器");
        }
        limit = config.maxResponseSize();
        this.processor = Objects.requireNonNull(processor);
        this.workers = Objects.requireNonNull(workers);
        mapper = JsonFieldBatch.mapper(policy);
        var paths = new HashMap<String, List<ProtectionPath>>();
        policy.routes().forEach((path, fields) ->
                paths.put(path, fields.stream().map(ProtectionPath::compile).toList()));
        routes = Map.copyOf(paths);
    }

    @Override
    public Mono<ProxyResponse> filter(ProxyExchange exchange, ProxyResponse reply) {
        if (!policy.enabled() || reply.localError()) return Mono.just(reply);
        String route = SecurityRequestContext.decodedPath(exchange.rawUri);
        var pointers = routes.get(route);
        if (pointers == null) return Mono.just(reply);
        int status = reply.status();
        if (HttpMessage.bodyless(exchange.method, status)) {
            return Mono.just(protect(reply, new byte[0]));
        }

        // 第一次切换负责解析与启动批处理，第二次切换避免在异步回调的网络线程中重建 JSON。
        return Mono.fromCallable(() -> {
                    var types = reply.headers().getAll("Content-Type");
                    if (types.size() != 1 || !JSON.matcher(types.getFirst().strip()).matches()
                            || status == 206 || reply.headers().contains("Content-Range")) {
                        throw new ProxyFailure(RESPONSE_PROCESSING);
                    }
                    if (reply.body().length > limit) throw new ProxyFailure(RESPONSE_SIZE);
                    return JsonFieldBatch.parse(mapper, policy, exchange.requestId, pointers, reply.body());
                }).subscribeOn(workers)
                .flatMap(batch -> Mono.fromFuture(auth == null
                        ? processor.process(exchange.requestId, route, batch.items())
                        : ((PolicyBasedFieldProcessor) processor).process(exchange.requestId, route, batch.items(),
                            RecordAuthorization.bind(auth, exchange.identity(), route, batch.root())))
                        .switchIfEmpty(Mono.error(() -> new ProxyFailure(RESPONSE_PROCESSING)))
                        .publishOn(workers)
                        .map(results -> {
                            try {
                                return protect(reply, batch.rebuild(mapper, policy, results, limit));
                            } catch (IOException invalid) {
                                throw new ProxyFailure(RESPONSE_PROCESSING);
                            }
                        }))
                .onErrorMap(PolicyBasedFieldProcessor.RecordDenied.class, error -> new ProxyFailure(BLOCKED))
                .onErrorMap(error -> !(error instanceof ProxyFailure), error -> new ProxyFailure(RESPONSE_PROCESSING))
                .timeout(Duration.ofMillis(policy.timeoutMs()), Mono.error(() -> new ProxyFailure(TIMEOUT)));
    }

    private static ProxyResponse protect(ProxyResponse reply, byte[] body) {
        var result = reply.withBody(body);
        result.headers().remove("Content-Encoding").remove("Expires").remove("Age").remove("CDN-Cache-Control")
                .remove("Surrogate-Control").set("Cache-Control", "private, no-store");
        return result;
    }
}
