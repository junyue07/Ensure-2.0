package com.ensure.proxy;

import com.ensure.engine.masking.AuthorizationContextProvider;
import com.ensure.proxy.ai.AiDispatcher;
import com.ensure.proxy.config.AiConfig;
import com.ensure.proxy.server.ReverseProxyServer;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.management.ManagementFactory;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static com.ensure.proxy.AiDemo.*;

/** 每种模式单独启动 JVM。回环客户端、上游和代理在同一进程，计时包含 HTTP 收发。 */
public final class AiHttpBenchmark {
    private static final int COUNT = 104;
    private static final Path CONFIG = Path.of("../config");

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        var upstream = upstream(0);
        Path mask = CONFIG.resolve("masking-ai.example.json");
        var temp = Files.createTempFile("synthetic-mask-", ".json");
        try {
            if ("rules".equals(mode)) {
                var doc = (ObjectNode) JSON.readTree(mask.toFile());
                doc.remove("sources");
                mask = Files.writeString(temp, doc.toString());
            }
            AuthorizationContextProvider identity = (id, route, path) -> READER;
            int port = upstream.port();
            try (var plain = "proxy".equals(mode) ? new ReverseProxyServer(
                    local(port,CONFIG.resolve("rules.json"),null,AiConfig.OFF), List.of(), List.of()) : null;
                 var app = switch (mode) {
                case "direct", "proxy" -> null;
                case "rules", "ai" -> ProxyApplication.withAuthorization(local(port,CONFIG.resolve("rules.json"),
                        mask, "ai".equals(mode) ? real() : AiConfig.OFF),identity);
                default -> throw new IllegalArgumentException("未知模式");
            }; var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
                 var pool = Executors.newFixedThreadPool(8)) {
                int target = plain != null ? plain.port() : app == null ? port : app.port();
                for (String path : List.of("normal","research","dual","projects")) {
                    for (int c : new int[]{1,4,8}) {
                        run(mode, app, client, pool, target, path, c);
                    }
                }
                System.out.printf("memory %s peakWorkingMiB=%.2f heapMiB=%.2f%n", mode, peak(),
                        ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed()/1048576.);
                if (app != null && app.aiStats() != null) System.out.println(app.aiStats());
            }
        } finally {
            upstream.disposeNow();
            Files.deleteIfExists(temp);
        }
    }

    private static double peak() throws Exception {
        var process = new ProcessBuilder("powershell.exe","-NoProfile","-NonInteractive","-Command",
                "[Diagnostics.Process]::GetProcessById(" + ProcessHandle.current().pid() + ").PeakWorkingSet64").start();
        try (var input = process.inputReader()) {
            return Long.parseLong(input.readLine()) / 1048576.;
        }
    }

    private static void run(String mode, ProxyApplication app, HttpClient client, ExecutorService pool,
                            int port, String path, int concurrency) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + port + "/demo/" + path))
                .timeout(Duration.ofSeconds(8)).build();
        var handler = HttpResponse.BodyHandlers.ofByteArray();
        byte[] expected = null;
        boolean ai = "ai".equals(mode);
        long warm = ai ? app.aiStats().successes() : 0;
        for (int i = 0; i < 8; i++) {
            var r = client.send(req, handler);
            if (r.statusCode() != 200 || expected != null && !Arrays.equals(expected,r.body())) {
                throw new IllegalStateException("预热响应异常");
            }
            expected = r.body();
        }
        if (ai && app.aiStats().successes() - warm != 8) throw new IllegalStateException("预热推理未完成");
        final byte[] reference = expected;
        var ready = new CountDownLatch(concurrency);
        var gate = new CountDownLatch(1);
        var times = new double[COUNT];
        var tasks = new ArrayList<Future<Integer>>();
        var hidden = new java.util.concurrent.atomic.AtomicInteger();
        for (int k = 0; k < concurrency; k++) {
            int offset = k;
            tasks.add(pool.submit(() -> {
                int matched = 0;
                ready.countDown();
                gate.await();
                for (int i = offset; i < COUNT; i += concurrency) {
                    long begin = System.nanoTime();
                    var r = client.send(req, handler);
                    times[i] = (System.nanoTime() - begin) / 1e6;
                    if (r.statusCode() != 200) continue;
                    if (Arrays.equals(reference, r.body())) matched++;
                    else if (ai && fullyHidden(path, r.body())) hidden.incrementAndGet();
                }
                return matched;
            }));
        }
        ready.await();
        AiDispatcher.Stats before = ai ? app.aiStats() : null;
        long start = System.nanoTime();
        gate.countDown();
        int ok = 0;
        for (var task : tasks) ok += task.get(60,TimeUnit.SECONDS);
        double seconds = (System.nanoTime() - start) / 1e9;
        long timeout = 0, rejected = 0, protectedCount = 0;
        if (ai) {
            var after = app.aiStats();
            timeout = after.timeouts() - before.timeouts();
            rejected = after.rejected() - before.rejected();
            long failed = after.fallbacks() - before.fallbacks();
            protectedCount = "normal".equals(path) ? Math.min(ok, failed) : hidden.get();
            // 正常空实体与失败都可能显示隐藏标记，必须同时按推理计数核对。
            if ("normal".equals(path)) ok -= Math.toIntExact(protectedCount);
            if (ok > after.successes() - before.successes() || protectedCount > failed) {
                throw new IllegalStateException("响应结果与推理统计不匹配");
            }
            if (after.requests() - before.requests() != COUNT) throw new IllegalStateException("请求统计不一致");
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT, "row %s %s %d %d %d %d %d %.2f %.2f %.2f %.2f %d %d%n",
                mode, path, concurrency, COUNT, ok, protectedCount, COUNT-ok-protectedCount,
                times[51], times[98], times[102], ok/seconds, timeout, rejected);
    }

    private static boolean fullyHidden(String path, byte[] body) throws Exception {
        var data = JSON.readTree(body).path("data");
        String marker = com.ensure.engine.FieldResults.HIDDEN;
        if ("projects".equals(path)) {
            if (!data.isArray() || data.size() != 4) return false;
            for (var row : data) if (!marker.equals(row.path("description").asText())) return false;
            return true;
        }
        return marker.equals(data.path("dual".equals(path) ? "content" : "description").asText());
    }
}
