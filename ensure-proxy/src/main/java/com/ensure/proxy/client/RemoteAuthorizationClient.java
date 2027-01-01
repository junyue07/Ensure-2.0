package com.ensure.proxy.client;

import com.ensure.engine.masking.AuthorizationContextProvider;
import com.ensure.proxy.auth.RemoteGrants;
import com.ensure.proxy.config.*;
import com.ensure.proxy.context.*;
import com.ensure.proxy.exception.ProxyFailure;
import com.ensure.proxy.handler.HttpMessage;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import io.netty.channel.ChannelOption;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.timeout.ReadTimeoutException;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.netty.http.client.HttpClient;
import reactor.netty.resources.ConnectionProvider;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;
import static com.ensure.proxy.exception.ProxyFailure.Error.*;

public final class RemoteAuthorizationClient implements AutoCloseable {
    private static final JsonMapper JSON=new JsonMapper();
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(RemoteAuthorizationClient.class);
    private final RemoteConfig config;
    private final ProxyConfig proxy;
    private final ConnectionProvider pool;
    private final HttpClient client;
    private final Scheduler workers;
    private final Semaphore slots;
    private final String key;
    private final LongAdder requests=new LongAdder(), success=new LongAdder(), unauthenticated=new LongAdder(),
            denied=new LongAdder(), timeout=new LongAdder(), errors=new LongAdder(), invalid=new LongAdder(),
            resources=new LongAdder(), micros=new LongAdder(), fallback=new LongAdder();

    public record Stats(long requests,long successes,long unauthenticated,long denied,long timeouts,long errors,
                        long invalid,long resources,long totalUs,int active,long fallback) {}

    public Stats stats() {
        return new Stats(requests.sum(),success.sum(),unauthenticated.sum(),denied.sum(),timeout.sum(),
                errors.sum(),invalid.sum(),resources.sum(),micros.sum(),config.concurrency()-slots.availablePermits(),fallback.sum());
    }

    public RemoteAuthorizationClient(ProxyConfig proxy,Scheduler workers) {
        this.proxy=proxy;
        this.config=proxy.remote();
        this.workers=workers;
        this.key=proxy.serviceKey().value();
        slots=new Semaphore(config.concurrency());
        pool=ConnectionProvider.builder("authorization").maxConnections(config.concurrency())
                .pendingAcquireMaxCount(config.concurrency()).pendingAcquireTimeout(Duration.ofMillis(config.connectMs())).build();
        try {
            client=SiteTls.secure(HttpClient.create(pool),proxy,true).option(ChannelOption.CONNECT_TIMEOUT_MILLIS,config.connectMs())
                .responseTimeout(Duration.ofMillis(config.timeoutMs())).disableRetry(true).followRedirect(false).compress(false);
        } catch (RuntimeException invalid) {
            pool.dispose();
            throw invalid;
        }
    }

    public Mono<AuthorizationContextProvider> authorize(ProxyExchange exchange, String route, JsonNode root, String binding) {
        long started=System.nanoTime();
        exchange.trail.stage="AUTHORIZATION";
        return authorize(exchange.requestId,route,root,binding,exchange.requestHeaders.get("Cookie"))
                .doOnSuccess(provider->{
                    exchange.trail.authMs=(System.nanoTime()-started)/1_000_000;
                    exchange.trail.auth="ALLOWED";
                    exchange.trail.stage="PROCESSING";
                }).doOnError(error->{
                    exchange.trail.authMs=(System.nanoTime()-started)/1_000_000;
                    exchange.trail.auth=error instanceof ProxyFailure ? error.getMessage() : "GRANT_SERVICE";
                });
    }

    Mono<AuthorizationContextProvider> authorize(String id,String route,JsonNode root,String binding,String cookie) {
        return Mono.defer(()-> {
            long start=System.nanoTime();
            if (!slots.tryAcquire()) {
                fallback.increment();
                errors.increment();
                LOG.warn("siteId={} requestId={} authorization=BUSY",proxy.siteId(),id);
                return Mono.error(new ProxyFailure(GRANT_SERVICE));
            }
            // 在向下游发出终止信号之前释放配额，取消也只释放一次。
            return Mono.using(()->slots, permit->Mono.defer(()->{
                var resource=config.routes().get(route);
                if (binding==null || !binding.matches("[a-zA-Z0-9_-]{1,64}:[a-zA-Z0-9_-]{16,128}"))
                    throw new ProxyFailure(GRANT_INVALID);
                var query=RemoteGrants.query(resource,root,config.maxResources());
                requests.increment();
                resources.add(query.resourceIds().size());
                return Mono.fromCallable(()->JSON.writeValueAsBytes(query))
                        .flatMap(body->post(id,cookie,body))
                        .publishOn(workers)
                        .map(bytes->{
                            RemoteGrants.Answer answer;
                            try { answer=AuthConfig.decode(bytes,RemoteGrants.Answer.class); }
                            catch (Exception invalid) { throw new ProxyFailure(GRANT_INVALID); }
                            return RemoteGrants.bind(resource,query,id,binding,answer);
                        });
            }).subscribeOn(workers)
              .timeout(Duration.ofMillis(config.timeoutMs()))
              .onErrorMap(t->!(t instanceof ProxyFailure),RemoteAuthorizationClient::transportError)
              .doOnSuccess(result->{success.increment(); record(id,start,"OK");})
              .doOnError(ProxyFailure.class,failure->{
                  fallback.increment();
                  switch(failure.getMessage()) {
                      case "GRANT_DENIED" -> denied.increment();
                      case "GRANT_AUTH" -> unauthenticated.increment();
                      case "GRANT_TIMEOUT" -> timeout.increment();
                      case "GRANT_INVALID" -> invalid.increment();
                      default -> errors.increment();
                  }
                  record(id,start,failure.getMessage());
              }),Semaphore::release,true);
        });
    }

    static ProxyFailure transportError(Throwable cause) {
        return new ProxyFailure(cause instanceof TimeoutException || cause instanceof ReadTimeoutException
                || cause instanceof ConnectTimeoutException ? GRANT_TIMEOUT : GRANT_SERVICE);
    }

    private void record(String id,long start,String outcome) {
        long us=(System.nanoTime()-start)/1000;
        micros.add(us);
        LOG.info("siteId={} requestId={} authorization={} authUs={}",proxy.siteId(),id,outcome,us);
    }

    // 新建出站头集合。授权端只收到所需会话、服务身份、请求关联 ID 及批量资源描述。
    private Mono<byte[]> post(String id,String cookie,byte[] body) {
        return client.headers(h->h.set("Content-Type","application/json").set("Cookie",cookie)
                        .set("X-Upstream-Key",key).set("X-Request-Id",id).set("Accept-Encoding","identity"))
                .headers(h->h.set("Host",proxy.authority()))
                .post().uri(config.origin()+config.path())
                .send((request,out)->out.sendByteArray(Mono.just(body)))
                .response((res,in)->{
                    int code=res.status().code();
                    if (code!=200) return Mono.<byte[]>error(new ProxyFailure(code==401?GRANT_AUTH:code==403?GRANT_DENIED:GRANT_SERVICE));
                    var headers=res.responseHeaders();
                    if (headers.getAll("Content-Type").size()!=1 || !HttpMessage.identity(headers)
                            || !headers.get("Content-Type").matches("(?i)application/json(?:;\\s*charset=utf-8)?")
                            || headers.contains("Set-Cookie")) return Mono.error(new ProxyFailure(GRANT_INVALID));
                    return HttpMessage.read(in,config.maxBytes(),GRANT_INVALID);
                }).single().doOnError(error->{ if (proxy.transport()!=null) proxy.transport().failure(error); });
    }

    @Override public void close() {
        pool.disposeLater().block(Duration.ofSeconds(5));
        LOG.info("siteId={} authorization closed {}",proxy.siteId(),stats());
    }
}
