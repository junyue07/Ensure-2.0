package com.ensure.proxy.filter;

import com.ensure.engine.FieldProcessor;
import com.ensure.engine.SecurityRequestContext;
import com.ensure.engine.masking.PolicyBasedFieldProcessor;
import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.config.AuthConfig;
import com.ensure.proxy.auth.RecordAuthorization;
import com.ensure.proxy.client.RemoteAuthorizationClient;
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
    private final com.ensure.proxy.config.Sites.Transport transport;
    private final AuthConfig auth;
    private final RemoteAuthorizationClient remote;
    private final int limit;
    private final FieldProcessor processor;
    private final Scheduler workers;
    private final JsonMapper mapper;
    private final Map<String, List<ProtectionPath>> routes;

    public JsonResponseFilter(ProxyConfig config, FieldProcessor processor, Scheduler workers) {
        this(config,processor,workers,null);
    }

    public JsonResponseFilter(ProxyConfig config, FieldProcessor processor, Scheduler workers,
                              RemoteAuthorizationClient remote) {
        if ((remote!=null)!=(config.remote()!=null)) throw new IllegalArgumentException("缺少匹配的授权客户端");
        this.remote=remote;
        transport=config.transport();
        policy = config.responsePolicy();
        auth = config.auth();
        if ((auth != null || remote!=null) && !(processor instanceof PolicyBasedFieldProcessor)) {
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
        var bindings=remote==null ? List.<String>of() : reply.headers().getAll("X-Resource-Binding");
        if (remote!=null) reply.headers().remove("X-Resource-Binding");
        if (!policy.enabled() || reply.localError()) return Mono.just(reply);
        String route = SecurityRequestContext.decodedPath(exchange.rawUri);
        var pointers = routes.get(route);
        if (pointers == null) return Mono.just(reply);
        int status = reply.status();
        if (remote!=null && (status!=200 || reply.headers().contains("Set-Cookie"))) {
            org.slf4j.LoggerFactory.getLogger(JsonResponseFilter.class)
                    .info("siteId={} requestId={} customerDenied status={}",exchange.siteId,exchange.requestId,status);
            return Mono.error(new ProxyFailure(status==401 ? CUSTOMER_AUTH : status==403 ? CUSTOMER_DENIED
                    : status==400 ? INVALID_INPUT : RESPONSE_PROCESSING));
        }
        if (HttpMessage.bodyless(exchange.method, status)) {
            return Mono.just(protect(reply, new byte[0]));
        }

        var mask=exchange.snapshot==null ? null : exchange.snapshot.masking();
        // 第一次切换负责解析与启动批处理，第二次切换避免在异步回调的网络线程中重建 JSON。
        exchange.trail.stage="JSON_PARSE";
        return Mono.fromCallable(() -> {
                    var types = reply.headers().getAll("Content-Type");
                    if (types.size() != 1 || !JSON.matcher(types.getFirst().strip()).matches()
                            || status == 206 || reply.headers().contains("Content-Range")) {
                        throw new ProxyFailure(RESPONSE_PROCESSING);
                    }
                    if (reply.body().length > limit) throw new ProxyFailure(RESPONSE_SIZE);
                    return JsonFieldBatch.parse(mapper, policy, exchange.requestId, pointers, reply.body());
                }).subscribeOn(workers)
                .doOnNext(batch -> exchange.trail.stage="PROCESSING")
                .flatMap(batch -> (remote!=null ? remote.authorize(exchange,route,batch.root(),
                                bindings.size()==1 ? bindings.getFirst() : null)
                        .flatMap(provider->Mono.fromFuture(((PolicyBasedFieldProcessor)processor)
                                .process(exchange.requestId,route,batch.items(),provider,mask,exchange.trail)))
                        : Mono.fromFuture(!(processor instanceof PolicyBasedFieldProcessor)
                        ? processor.process(exchange.requestId, route, batch.items())
                        : ((PolicyBasedFieldProcessor) processor).process(exchange.requestId, route, batch.items(),
                            auth==null ? null : RecordAuthorization.bind(auth, exchange.identity(), route, batch.root()),mask,exchange.trail)))
                        .switchIfEmpty(Mono.error(() -> new ProxyFailure(RESPONSE_PROCESSING)))
                        .publishOn(workers)
                        .map(results -> {
                            try {
                                exchange.trail.stage="REBUILD";
                                var rebuilt=batch.rebuild(mapper, policy, results, limit);
                                if (transport!=null) transport.masked.add(results.stream().filter(r ->
                                        r.processingStatus()!=com.ensure.contracts.ProcessingStatus.KEEP).count());
                                // rebuild 已按 itemId 校验完整性。每个实际指针只计最终动作。
                                var originals = new java.util.HashMap<String,String>();
                                batch.items().forEach(i -> originals.put(i.itemId(), i.originalText()));
                                for (var result : results) {
                                    exchange.fallback |= result.fallback();
                                    String old = originals.get(result.itemId());
                                    switch (result.action()) {
                                        case HIDE -> { if (!old.equals(com.ensure.engine.FieldResults.HIDDEN)) exchange.hidden++; }
                                        case PARTIAL -> { if (!old.equals(result.processedText())) exchange.partial++; }
                                        case REPLACE -> { if (!old.equals(result.processedText())) exchange.replaced++; }
                                        case KEEP -> { }
                                    }
                                }
                                return protect(reply, rebuilt);
                            } catch (IOException invalid) {
                                throw new ProxyFailure(RESPONSE_PROCESSING);
                            }
                        }))
                .onErrorMap(PolicyBasedFieldProcessor.RecordDenied.class, error -> new ProxyFailure(BLOCKED))
                .onErrorMap(error -> !(error instanceof ProxyFailure), error -> new ProxyFailure(RESPONSE_PROCESSING))
                .timeout(Duration.ofMillis(policy.timeoutMs()), Mono.error(() -> new ProxyFailure(TIMEOUT)))
                .doOnError(error -> {
                    exchange.fallback = !(error instanceof ProxyFailure failure && failure.accessDenied());
                    if (transport!=null) transport.fallbacks.increment();
                });
    }

    private static ProxyResponse protect(ProxyResponse reply, byte[] body) {
        var result = reply.withBody(body);
        result.headers().remove("Content-Encoding").remove("Expires").remove("Age").remove("CDN-Cache-Control")
                .remove("Surrogate-Control").set("Cache-Control", "private, no-store");
        return result;
    }
}
