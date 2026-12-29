package com.ensure.proxy;

import com.ensure.contracts.SecurityEvent;
import com.ensure.proxy.SecuritySamples.Label;
import com.ensure.proxy.SecuritySamples.Sample;
import com.ensure.proxy.audit.AsyncAuditPublisher;
import com.ensure.proxy.config.*;
import com.ensure.proxy.filter.WafRequestFilterAdapter;
import com.ensure.proxy.server.ReverseProxyServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;

import static com.ensure.contracts.SecurityEvent.Type.*;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(30)
class SecurityRulesIntegrationTest {
    private static final String HOST = "127.0.0.1";
    private static final Path EXAMPLE = Path.of("../config/rules-security.example.json");
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path directory;
    private Path file;
    private DisposableServer upstream;
    private RuleReloadService rules;
    private AsyncAuditPublisher audit;
    private Scheduler workers;
    private WafRequestFilterAdapter adapter;
    private ReverseProxyServer proxy;
    private HttpClient client;
    private final AtomicInteger visits = new AtomicInteger();
    private final LinkedBlockingQueue<SecurityEvent> events = new LinkedBlockingQueue<>(128);

    @BeforeEach
    void start() throws Exception {
        file = Files.copy(EXAMPLE, directory.resolve("rules.json"));
        upstream = HttpServer.create().host(HOST).port(0).handle((req, res) -> {
            visits.incrementAndGet();
            return res.sendString(Mono.just("local-upstream"));
        }).bindNow();
        var config = new ProxyConfig(HOST, 0, HOST, upstream.port(), 2000, 5000, 8192, 8192,
                new RuleFileConfig(file, true, 25), 128);
        rules = new RuleReloadService(config.rules());
        audit = new AsyncAuditPublisher(config.auditQueueCapacity(), events::add);
        workers = Schedulers.newBoundedElastic(2, 16, "security-test");
        adapter = new WafRequestFilterAdapter(rules.chain(), audit, workers);
        proxy = new ReverseProxyServer(config, List.of(adapter), List.of());
        client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).version(HttpClient.Version.HTTP_1_1).build();
    }

    @AfterEach
    void stop() {
        if (client != null) client.close();
        if (proxy != null) proxy.close();
        if (workers != null) workers.dispose();
        if (rules != null) rules.close();
        if (upstream != null) upstream.disposeNow();
        if (audit != null) {
            audit.close();
            assertEquals(0, audit.stats().failed());
            assertEquals(0, audit.stats().dropped());
            assertTrue(events.isEmpty());
        }
    }

    private record Observation(Label label, List<SecurityEvent> hits, boolean blocked) {}

    /** 串行发送，以计数增量等待异步事件，再逐条核对代理生成的请求 ID。 */
    private Observation send(Sample sample) throws Exception {
        int before = visits.get();
        var start = adapter.stats();
        var request = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + proxy.port() + sample.uri()))
                .timeout(Duration.ofSeconds(6)).header("Authorization", "Bearer synthetic-auth")
                .header("Cookie", "test=synthetic-cookie");
        if (sample.body() != null) {
            request.header("Content-Type", sample.media() + "; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(sample.body()));
        }
        var response = client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        boolean blocked = response.statusCode() == 403;
        assertEquals(blocked ? 0 : 1, visits.get() - before);
        String id = response.headers().firstValue("X-Request-Id").orElseThrow();
        if (blocked) {
            assertEquals(id, JSON.readTree(response.body()).path("requestId").asText());
        } else {
            assertEquals(200, response.statusCode());
            assertEquals("local-upstream", response.body());
        }

        var end = adapter.stats();
        long alerts = end.ruleAlerts() - start.ruleAlerts();
        long blocks = end.ruleBlocks() - start.ruleBlocks();
        assertEquals(blocked ? 1 : 0, blocks);
        var hits = new ArrayList<SecurityEvent>();
        for (int i = 0; i < alerts + blocks; i++) {
            var event = events.poll(3, SECONDS);
            assertNotNull(event);
            assertEquals(id, event.requestId());
            assertEquals(i < alerts ? RULE_ALERT : RULE_BLOCK, event.eventType());
            assertEquals(rules.status().version(), event.policyVersion());
            String log = event.toString();
            for (String marker : List.of("synthetic-auth", "synthetic-cookie", "synthetic-query", "synthetic-body",
                    "UNION SELECT", "<script", "<svg", "fixture", "课堂笔记", "摘要第一行")) {
                assertFalse(log.contains(marker), "审计中出现样本原文");
            }
            hits.add(event);
        }
        return new Observation(sample.label(), hits, blocked);
    }

    @Test
    void evaluateSyntheticCorpusOverHttp() throws Exception {
        var samples = SecuritySamples.corpus();
        assertEquals(24, samples.stream().filter(s -> s.label() == Label.NORMAL).count());
        for (var label : List.of(Label.SQL, Label.XSS, Label.PATH, Label.PARAM)) {
            assertEquals(8, samples.stream().filter(s -> s.label() == label).count());
        }
        assertEquals(samples.size(), new HashSet<>(samples).size());
        var observations = new ArrayList<Observation>();
        for (var sample : samples) observations.add(send(sample));
        System.out.println("category TP FP TN FN Precision Recall F1 FPR hitRequests alertRequests blockedRequests");
        for (var category : List.of(Label.SQL, Label.XSS, Label.PATH, Label.PARAM)) {
            report(category.name(), observations);
        }
        report("ALL", observations);
        assertEquals(0, observations.stream().filter(o -> o.label == Label.NORMAL && o.blocked).count());

        // 补测大小写和目录分隔符的对称规则，不把追加的回归请求混入固定评估集。
        var lower = send(new Sample(Label.SQL, "/notes", "text/plain", "fragment' or 4="));
        assertFalse(lower.blocked);
        var windows = send(new Sample(Label.PATH, "/files?q=demo%5C..%5C..%5Cfixture", null, null));
        assertTrue(windows.blocked);
        observations.addAll(List.of(lower, windows));
        var triggered = new HashSet<String>();
        for (var observation : observations) {
            if (observation.label == Label.NORMAL) continue;
            for (var hit : observation.hits) {
                assertEquals(observation.label.name(), category(hit));
                triggered.add(hit.ruleId());
            }
        }
        assertEquals(rules.status().enabledCount(), triggered.size(), "每条规则都应有对应的风险样本");
    }

    private static String category(SecurityEvent hit) {
        return hit.ruleId().split("-", 2)[0].toUpperCase(Locale.ROOT);
    }

    /** 每类仅使用本类风险样本和公共正常集。按请求去重，合计重新遍历全体样本。 */
    private static void report(String name, List<Observation> observations) {
        int tp = 0, fp = 0, tn = 0, fn = 0, alerts = 0, blocked = 0;
        boolean all = name.equals("ALL");
        for (var row : observations) {
            boolean risk = row.label != Label.NORMAL;
            if (!all && risk && !name.equals(row.label.name())) continue;
            var hits = row.hits.stream().filter(h -> all || category(h).equals(name)).toList();
            if (hits.isEmpty()) {
                if (risk) fn++;
                else tn++;
            } else {
                if (risk) tp++;
                else fp++;
            }
            if (hits.stream().anyMatch(h -> h.eventType() == RULE_ALERT)) alerts++;
            if (row.blocked && hits.stream().anyMatch(h -> h.eventType() == RULE_BLOCK)) blocked++;
        }
        System.out.printf(Locale.ROOT, "%s %d %d %d %d %.4f %.4f %.4f %.4f %d %d %d%n",
                name, tp, fp, tn, fn, (double) tp / (tp + fp), (double) tp / (tp + fn),
                2.0 * tp / (2 * tp + fp + fn), (double) fp / (fp + tn), tp + fp, alerts, blocked);
        assertTrue(tp > 0 && tn > 0 && alerts > 0 && blocked > 0, name);
    }

    @Test
    void recordsAlertBeforeBodyInspectionWithoutRetainingInput() throws Exception {
        var result = send(new Sample(Label.SQL, "/notes?q=synthetic-query%27+OR+1%3D",
                "text/plain", "synthetic-body' UNION SELECT "));
        assertFalse(result.blocked);
        assertEquals(List.of("sql-condition-upper", "sql-body-upper"),
                result.hits.stream().map(SecurityEvent::ruleId).toList());
    }

    @Test
    void updatesActionAndRejectsUnsupportedPatternWithoutRestart() throws Exception {
        var sample = new Sample(Label.PATH, "/files?name=..%2Ffixture", null, null);
        var initial = send(sample);
        assertFalse(initial.blocked);
        assertEquals(RULE_ALERT, initial.hits.getFirst().eventType());

        var root = (ObjectNode) JSON.readTree(Files.readAllBytes(file));
        var target = (ObjectNode) root.withArray("rules").valueStream()
                .filter(rule -> rule.path("ruleId").asText().equals("path-single-slash"))
                .findFirst().orElseThrow();
        target.put("action", "BLOCK");
        replace(root.put("version", 2));
        await(() -> rules.status().version() == 2);
        assertTrue(send(sample).blocked);

        target.put("pattern", "unsupported+");
        target.put("action", "ALERT");
        replace(root.put("version", 3));
        await(() -> rules.status().failures() > 0);
        assertEquals(2, rules.status().version());
        assertTrue(send(sample).blocked);
        assertEquals(1, visits.get());
    }

    private void replace(ObjectNode root) throws Exception {
        TestConfigFiles.replace(Files.write(file.resolveSibling("next.json"), JSON.writeValueAsBytes(root)), file);
    }

    private static void await(BooleanSupplier condition) {
        long start = System.nanoTime();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - start > SECONDS.toNanos(5)) fail("未观察到文件轮询结果");
            LockSupport.parkNanos(MILLISECONDS.toNanos(5));
        }
    }
}
