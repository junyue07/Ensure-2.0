package com.ensure.proxy;

import com.ensure.proxy.ai.SharedModel;
import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.ensure.proxy.config.LabChannel.*;

/** 独立回环入口。不经过客户监听器、请求过滤链或站点计量。 */
final class LabServer implements AutoCloseable {
    private final ObjectMapper json = new ObjectMapper();
    private final DisposableServer server;
    private final LabChannel channel;
    private final Map<String,MultiSiteServer.Entry> sites;
    private final SharedModel shared;
    private final String modelVersion;
    private final Map<String,Long> seen = new HashMap<>();
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,
            new SynchronousQueue<>(),Thread.ofPlatform().daemon(true).priority(Thread.MIN_PRIORITY).name("lab-inference").factory());

    LabServer(LabChannel channel, Map<String,MultiSiteServer.Entry> sites, AiConfig config, SharedModel model)
            throws IOException {
        this.channel = channel;
        this.sites = sites;
        shared = model;
        modelVersion = HotConfig.hash(Files.readAllBytes(Path.of(config.modelDirectory(),"manifest.json")));
        server = HttpServer.create().host("127.0.0.1").port(PORT).idleTimeout(Duration.ofSeconds(5))
                .httpRequestDecoder(d -> d.maxHeaderSize(2048).maxInitialLineLength(256))
                .handle((req,res) -> {
                    res.keepAlive(false).header("Cache-Control","no-store");
                    String signature = req.requestHeaders().get("X-Lab");
                    int length;
                    try { length = req.requestHeaders().getInt("Content-Length",-1); }
                    catch (NumberFormatException invalid) { return res.status(400).send(); }
                    if (!req.method().name().equals("POST") || !req.uri().equals(PATH)
                            || signature == null || signature.length()!=64 || length<=0 || length>LIMIT
                            || req.requestHeaders().contains("Transfer-Encoding"))
                        return res.status(400).send();
                    return req.receive().aggregate().asByteArray().timeout(Duration.ofSeconds(2))
                            .flatMap(bytes -> {
                                if (!channel.verify(signature,"request",bytes)) return res.status(403).send().then();
                                return execute(bytes).flatMap(reply -> {
                                    res.header("X-Lab",channel.sign(signature,reply));
                                    return res.sendByteArray(Mono.just(reply)).then();
                                }).onErrorResume(error -> res.hasSentHeaders() ? Mono.empty() :
                                        res.status(error instanceof RejectedExecutionException ? 429 : 504).send().then());
                            });
                }).bindNow();
    }

    // 零等待队列。超时后 JNI 实际返回才释放工作槽及模型租约。
    private Mono<byte[]> execute(byte[] bytes) {
        var cancelled = new AtomicBoolean();
        long deadline = System.nanoTime()+TimeUnit.SECONDS.toNanos(2);
        return Mono.<byte[]>create(sink -> {
            sink.onCancel(()->cancelled.set(true));
            worker.execute(()->{
                try {
                    Request request = json.readValue(bytes, Request.class);
                    var input = request.input();
                    long now = System.currentTimeMillis();
                    seen.values().removeIf(until -> until < now);
                    if (request.timestamp()<now-5000 || request.timestamp()>now+5000 || seen.size()>=256
                            || seen.putIfAbsent(request.nonce(),request.timestamp()+5000)!=null || !input.valid())
                        throw new IllegalArgumentException("INVALID_INPUT");
                    if (!com.ensure.proxy.config.RuleReloadService.instance().equals(request.instance()))
                        throw new IllegalArgumentException("STALE");
                    var site = sites.get(input.site());
                    if (site == null || !site.config().ai().enabled()) throw new IllegalArgumentException("AI_OFF");
                    var snapshot = site.app().confirmedMask(input.version(),request.digest());
                    if (snapshot == null) throw new IllegalArgumentException("STALE");
                    if (sites.values().stream().anyMatch(entry -> {
                        var stats = entry.app().aiStats();
                        return stats != null && (stats.queued()>0 || stats.active()>=entry.config().ai().workerThreads());
                    })) throw new RejectedExecutionException();
                    try (var backend = shared.acquire()) {
                        var result = LabAnalysis.analyze(input,snapshot,modelVersion,backend,
                                () -> cancelled.get() || System.nanoTime()>=deadline);
                        if (site.app().confirmedMask(input.version(),request.digest()) != snapshot)
                            throw new IllegalArgumentException("STALE");
                        sink.success(json.writeValueAsBytes(result));
                    }
                } catch (RejectedExecutionException busy) { sink.error(busy); }
                catch (Exception | LinkageError ex) {
                    String code = ex instanceof IllegalArgumentException && List.of("FIELD","STALE","AI_OFF",
                            "INVALID_INPUT","TOO_LONG","LIMIT_EXCEEDED","INCOMPLETE","TIMEOUT","INVALID_ENTITY")
                            .contains(Objects.toString(ex.getMessage(),"")) ? ex.getMessage() : "INFERENCE_FAILED";
                    sink.success(("{\"error\":\""+code+"\"}").getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                }
            });
        }).timeout(Duration.ofSeconds(2));
    }

    @Override public void close() {
        server.disposeNow();
        worker.shutdown();
        try { worker.awaitTermination(3, TimeUnit.SECONDS); }
        catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
    }
}
