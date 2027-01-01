package com.ensure.proxy.client;

import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.context.ProxyExchange;
import com.ensure.proxy.context.ProxyResponse;
import com.ensure.proxy.exception.ProxyFailure;
import com.ensure.proxy.handler.HttpMessage;
import io.netty.channel.ChannelOption;
import io.netty.handler.codec.http.HttpMethod;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;

import java.time.Duration;

import static com.ensure.proxy.exception.ProxyFailure.Error.*;

public final class UpstreamClient {
    private final ProxyConfig config;
    private final HttpClient client;

    public UpstreamClient(ProxyConfig config, ConnectionProvider pool) {
        this.config = config;
        client = com.ensure.proxy.config.SiteTls.secure(HttpClient.create(pool),config,false)
                .option(ChannelOption.CONNECT_TIMEOUT_MILLIS, config.connectTimeoutMs())
                .responseTimeout(Duration.ofMillis(config.responseTimeoutMs()))
                .disableRetry(true).followRedirect(false).compress(false);
    }

    /** 始终拼接可信源站与原始路径，禁止客户端 Host、绝对 URI 或重定向选择目的地。 */
    public Mono<ProxyResponse> forward(ProxyExchange exchange, byte[] body) {
        var headers = HttpMessage.endToEnd(exchange.requestHeaders);
        headers.remove("Host").remove("Expect").remove("Content-Length").remove("X-Upstream-Key");
        // 只在可信源站、已完成认证且受响应保护的精确只读路径上注入，不进入请求上下文。
        if (config.remote()!=null && config.remote().routes().containsKey(exchange.rawUri.split("[?]",2)[0])) {
            if (!"GET".equals(exchange.method) || !headers.contains("Cookie")) return Mono.error(new ProxyFailure(UNAUTHORIZED));
            headers.set("X-Upstream-Key",config.serviceKey().value());
        } else if (config.auth() != null && config.serviceKey() != null && exchange.identity() != null && "GET".equals(exchange.method)
                && config.auth().routes().containsKey(exchange.rawUri.split("[?]", 2)[0])) {
            headers.remove("Cookie").remove("Authorization");
            headers.set("X-Upstream-Key", config.serviceKey().value());
        }
        headers.remove("Forwarded").remove("X-Forwarded-Host").remove("X-Forwarded-Proto");
        headers.set("Host", config.authority());
        headers.set("Accept-Encoding", "identity");
        headers.set("X-Request-Id", exchange.requestId);
        headers.set("Content-Length", body.length);
        return client.headers(h -> h.set(headers))
                .request(HttpMethod.valueOf(exchange.method))
                .uri(config.origin() + exchange.rawUri)
                .send((request, out) -> out.sendByteArray(Mono.just(body)))
                .response((response, inbound) -> {
                    exchange.trail.upstream=response.status().code();
                    if (response.status().code() == 101) return Mono.error(new ProxyFailure(UPSTREAM));
                    // HEAD、304 等响应的编码描述对应资源，本次没有需要解码的正文。
                    if (!HttpMessage.bodyless(exchange.method, response.status().code())
                            && !HttpMessage.identity(response.responseHeaders())) {
                        return Mono.error(new ProxyFailure(UPSTREAM_ENCODING));
                    }
                    var endToEnd = HttpMessage.endToEnd(response.responseHeaders());
                    endToEnd.remove("X-Upstream-Key");
                    return HttpMessage.read(inbound, config.maxResponseSize(), RESPONSE_SIZE)
                            .map(bytes -> new ProxyResponse(response.status().code(), endToEnd, bytes));
                })
                .single()
                // 除读空闲超时外，还要限制持续缓慢分块时的总等待时间。
                .timeout(Duration.ofMillis((long) config.connectTimeoutMs() + config.responseTimeoutMs()))
                .doOnSuccess(reply -> {
                    if (config.transport()!=null) {
                        config.transport().forwarded.increment();
                        if (reply.status()>=500) config.transport().upstreamErrors.increment();
                    }
                })
                .doOnError(error -> {
                    if (config.transport()!=null) {
                        config.transport().upstreamErrors.increment();
                        config.transport().failure(error);
                    }
                })
                .onErrorMap(ProxyFailure::upstream);
    }
}
