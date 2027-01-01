package com.ensure.proxy.handler;

import com.ensure.proxy.client.UpstreamClient;
import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.context.ProxyExchange;
import com.ensure.proxy.context.ProxyResponse;
import com.ensure.proxy.exception.ProxyFailure;
import com.ensure.proxy.filter.RequestFilter;
import com.ensure.proxy.filter.ResponseFilter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.publisher.SignalType;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.ensure.proxy.exception.ProxyFailure.Error.*;

public final class ProxyHandler {
    private static final Logger LOG = LoggerFactory.getLogger(ProxyHandler.class);
    private static final List<String> METHODS = List.of("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS", "HEAD");
    private final com.ensure.proxy.config.RuleReloadService rules;
    private final ProxyConfig config;
    private final UpstreamClient upstream;
    private final List<RequestFilter> requests;
    private final List<ResponseFilter> responses;

    public ProxyHandler(ProxyConfig config, UpstreamClient upstream,
                        List<RequestFilter> requests, List<ResponseFilter> responses) {
        this(config,upstream,requests,responses,null);
    }

    public ProxyHandler(ProxyConfig config, UpstreamClient upstream, List<RequestFilter> requests,
                        List<ResponseFilter> responses, com.ensure.proxy.config.RuleReloadService rules) {
        this.rules=rules;
        this.config = config;
        this.upstream = upstream;
        this.requests = List.copyOf(requests);
        this.responses = List.copyOf(responses);
    }

    public Mono<Void> handle(HttpServerRequest req, HttpServerResponse res) {
        if (config.transport()!=null) config.transport().requests.increment();
        var exchange = new ProxyExchange(req, config.origin(),config.siteId(),rules==null ? null : rules.snapshot());
        exchange.trail.mode=config.remote()!=null?"REMOTE":config.auth()!=null?"LOCAL":"PASSTHROUGH";
        // 所有可恢复错误在提交前转换。写出阶段失败时禁止再次发送错误正文。
        return Mono.defer(() -> process(req, exchange))
                .onErrorResume(error -> {
                    exchange.trail.error=error instanceof ProxyFailure ? error.getMessage() : "INTERNAL";
                    if(exchange.trail.error.startsWith("CUSTOMER_")) exchange.trail.auth=exchange.trail.error;
                    res.keepAlive(false);
                    return Mono.just(ProxyFailure.response(error, exchange.requestId));
                })
                .flatMap(reply -> {
                    if (reply.localError()) exchange.partial=exchange.hidden=exchange.replaced=0;
                    return write(res, exchange, reply);
                })
                .doFinally(signal -> {
                    if (rules!=null && !exchange.rawUri.equals("/health") && !exchange.rawUri.startsWith("/health?"))
                        rules.metrics.record(exchange,signal==SignalType.ON_COMPLETE);
                    log(exchange, signal);
                });
    }

    private Mono<ProxyResponse> process(HttpServerRequest req, ProxyExchange exchange) {
        if (!METHODS.contains(exchange.method)) throw new ProxyFailure(METHOD);
        if (!exchange.rawUri.startsWith("/") || exchange.rawUri.contains("#")
                || exchange.requestHeaders.contains("Upgrade")) throw new ProxyFailure(TARGET);
        try {
            String path=com.ensure.engine.SecurityRequestContext.decodedPath(exchange.rawUri);
            if(config.responsePolicy().routes().containsKey(path) ||
                    config.remote()!=null && config.remote().publicPaths().contains(path)) {
                exchange.trail.route=path;
            }
        } catch (IllegalArgumentException ignored) { /* 未匹配的 URI 不进入审计 */ }
        if (!HttpMessage.identity(exchange.requestHeaders)) throw new ProxyFailure(ENCODING);
        String length = exchange.requestHeaders.get("Content-Length");
        int limit = config.auth() != null && exchange.rawUri.startsWith("/auth/")
                ? Math.min(2048, config.maxRequestSize()) : config.maxRequestSize();
        if (length != null && Long.parseLong(length) > limit) throw new ProxyFailure(REQUEST_SIZE);
        return HttpMessage.read(req.receive(), limit, REQUEST_SIZE)
                .flatMap(bytes -> filterRequest(exchange, bytes))
                .flatMap(reply -> filterResponse(exchange, reply));
    }

    private Mono<ProxyResponse> filterRequest(ProxyExchange exchange, byte[] body) {
        Mono<ProxyResponse> chain = Mono.empty();
        for (var filter : requests) {
            // 每个实际执行的过滤器独享一份副本，上游始终收到原始字节。
            chain = chain.switchIfEmpty(Mono.defer(() -> filter.filter(exchange, body.clone())));
        }
        return limitWait(chain).switchIfEmpty(Mono.defer(() -> { exchange.trail.attempted=true; return upstream.forward(exchange, body); }));
    }

    private Mono<ProxyResponse> filterResponse(ProxyExchange exchange, ProxyResponse reply) {
        exchange.responseStatus = reply.status();
        Mono<ProxyResponse> chain = Mono.just(reply);
        for (var filter : responses) {
            chain = chain.flatMap(current -> {
                exchange.responseStatus = current.status();
                return filter.filter(exchange, current);
            }).switchIfEmpty(Mono.error(() -> new ProxyFailure(INTERNAL)));
        }
        return limitWait(chain).map(result -> {
            // 本地固定错误模板独立于上游容量。过滤器替换正文后仍需检查新内容。
            if (!result.localError() && result.body().length > config.maxResponseSize()) {
                throw new ProxyFailure(RESPONSE_SIZE);
            }
            return result;
        });
    }

    private Mono<ProxyResponse> limitWait(Mono<ProxyResponse> chain) {
        return chain.timeout(Duration.ofMillis(config.responseTimeoutMs()),
                Mono.error(() -> new ProxyFailure(TIMEOUT)));
    }

    private Mono<Void> write(HttpServerResponse res, ProxyExchange exchange, ProxyResponse reply) {
        int status = reply.status();
        exchange.responseStatus = status;
        var headers = HttpMessage.endToEnd(reply.headers());
        boolean head = exchange.method.equals("HEAD");
        if (status == 204) headers.remove("Content-Length");
        else if (status == 205) headers.set("Content-Length", 0);
        else if (status != 304 && (!head || reply.body().length > 0)) {
            headers.set("Content-Length", reply.body().length);
        }
        if (status == 405 && !headers.contains("Allow")) headers.set("Allow", String.join(", ", METHODS));
        headers.set("X-Request-Id", exchange.requestId);
        res.status(status).chunkedTransfer(false);
        // setAll 逐项覆盖同名字段，add 才能完整保留多条 Set-Cookie。
        res.responseHeaders().add(headers);
        if (HttpMessage.bodyless(exchange.method, status) || reply.body().length == 0) return res.send();
        return res.sendByteArray(Mono.just(reply.body())).then();
    }

    private static void log(ProxyExchange exchange, SignalType signal) {
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exchange.startNanos);
        int status = signal == SignalType.CANCEL ? 499 : exchange.responseStatus;
        String id = exchange.requestId;
        String site = exchange.siteId;
        String method = exchange.method;
        String route = (String) exchange.attributes.getOrDefault("routeId", "-");
        // 控制台输出移出 I/O 线程，日志任务不捕获请求头、正文或查询串。
        Schedulers.boundedElastic().schedule(() ->
                LOG.info("siteId={} requestId={} method={} routeId={} status={} durationMs={}", site, id, method, route, status, ms));
    }
}
