package com.ensure.proxy.config;

import com.ensure.contracts.SecurityAction;
import com.ensure.engine.RuleCompiler;
import com.ensure.engine.SecurityRequestContext;
import com.ensure.proxy.ProxyApplication;
import com.ensure.proxy.filter.WafRequestFilterAdapter;
import com.ensure.proxy.server.ReverseProxyServer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.server.HttpServer;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.nio.file.attribute.FileTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.stream.IntStream;

import static com.ensure.contracts.SecurityAction.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class RuleReloadServiceTest {
    private static final String RULE = """
            {"ruleId":"sample","ruleName":"路径","ruleType":"URL","enabled":true,"priority":1,
             "pattern":"^/sample$","action":"BLOCK","riskLevel":"HIGH","description":"合成",
             "queryTarget":"BOTH","allowedIps":[]}
            """;
    private static final String HOST = "127.0.0.1";
    @TempDir Path directory;
    private Path path;

    @BeforeEach void prepare() {
        path = directory.resolve("rules.json");
    }

    private String json(long version, String rules) {
        return "{\"version\":" + version + ",\"rules\":[" + rules + "]}";
    }

    private void replace(String content) throws IOException {
        Path next = Files.writeString(directory.resolve("next.json"), content);
        Files.move(next, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private RuleReloadService open(boolean enabled) throws IOException {
        return new RuleReloadService(new RuleFileConfig(path, enabled, 30));
    }

    private SecurityRequestContext request(String uri, String body) {
        return new SecurityRequestContext("local", HOST, "POST", uri,
                Map.of("Content-Type", List.of("text/plain")), body.getBytes(UTF_8));
    }

    private void await(BooleanSupplier condition) {
        long start = System.nanoTime();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - start > SECONDS.toNanos(5)) fail("未在限定时间内观察到状态变化");
            LockSupport.parkNanos(MILLISECONDS.toNanos(5));
        }
    }

    private void reject(String content) throws IOException {
        replace(content);
        assertThrows(IOException.class, () -> open(false));
    }

    private String trafficPolicy(int version, int limit, int duration) {
        return """
                {"version":%d,"rules":[%s],
                 "rateLimit":{"enabled":true,"scope":"IP","windowSeconds":30,
                     "maxRequests":%d,"maxTrackedKeys":5},
                 "ban":{"enabled":true,"baseBanSeconds":%d,"maxBanSeconds":3600,"historyTtlSeconds":86400}}
                """.formatted(version, RULE, limit, duration);
    }

    @Test void legacyPolicyDoesNotEnableTrafficControls() throws Exception {
        replace(json(1, RULE));
        try (var service = open(false)) {
            var traffic = service.chain().active().traffic();
            for (int i = 0; i < 150; i++) traffic.check(HOST, "/sample");
            assertEquals(0, traffic.windowKeys());
            assertEquals(0, traffic.activeBans());
        }
    }

    @Test void invalidPolicyCannotPartiallyPublishOrLoseState() throws Exception {
        replace(trafficPolicy(1, 1, 60));
        try (var service = open(true)) {
            var first = service.chain().active();
            first.traffic().check(HOST, "/sample");
            replace(trafficPolicy(2, 2, -1).replace("BLOCK", "ALERT"));
            await(() -> service.status().failures() == 1);
            assertSame(first, service.chain().active());
            assertEquals(BLOCK, service.chain().evaluate(request("/sample", "")).action());
            replace(trafficPolicy(2, 1, 60).replace("BLOCK", "ALERT"));
            await(() -> service.status().version() == 2);
            var second = service.chain().active();
            assertSame(first.traffic(), second.traffic());
            assertEquals(60, second.traffic().check(HOST, "/sample").ban().durationSeconds());
            replace(trafficPolicy(3, 2, 30));
            await(() -> service.status().version() == 3);
            var third = service.chain().active();
            assertNotSame(second.traffic(), third.traffic());
            assertEquals(0, third.traffic().windowKeys());
            assertFalse(third.traffic().isBanned(HOST));
            assertTrue(second.traffic().isBanned(HOST));
            assertEquals(1, third.traffic().check(HOST, "/sample").rate().remaining());
        }
    }

    @Test void malformedTrafficPoliciesRejected() throws Exception {
        reject(trafficPolicy(1, 0, 60));
        reject(trafficPolicy(1, 1, 3601));
        reject(trafficPolicy(1, 1, 60).replace("\"IP\"", "\"RAW_URI\""));
        reject(trafficPolicy(1, 1, 60).replace("\"maxRequests\":1,", ""));
        reject(trafficPolicy(1, 1, 60).replace("\"maxTrackedKeys\":5", "\"maxTrackedKeys\":0"));
        reject(trafficPolicy(1, 1, 60).replace("\"ban\":", "\"ban\":null,\"other\":"));
    }

    @Test void applicationClosesTrafficWorkersAuditAndReloadThreads() throws Exception {
        replace(trafficPolicy(1, 1, 60));
        var config = new ProxyConfig(HOST, 0, HOST, 19090, 1000, 3000, 1024, 1024,
                new RuleFileConfig(path, true, 50), 32);
        var before = Thread.getAllStackTraces().keySet();
        var owned = new HashSet<Thread>();
        var app = new ProxyApplication(config);
        try (app; var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var req = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + app.port() + "/sample")).build();
            var handler = HttpResponse.BodyHandlers.ofString();
            assertEquals(403, client.send(req, handler).statusCode());
            assertEquals(429, client.send(req, handler).statusCode());
            assertEquals(403, client.send(req, handler).statusCode());
            assertEquals(1, app.stats().activeBans());
            assertTrue(app.unban(HOST));
            assertEquals(0, app.stats().activeBans());
            for (var thread : Thread.getAllStackTraces().keySet()) {
                String name = thread.getName();
                if (!before.contains(thread) && (name.equals("ensure-audit") || name.equals("ensure-rule-reload")
                        || name.startsWith("waf-"))) owned.add(thread);
            }
            assertTrue(owned.stream().anyMatch(t -> t.getName().equals("ensure-audit")));
            assertTrue(owned.stream().anyMatch(t -> t.getName().equals("ensure-rule-reload")));
            assertTrue(owned.stream().anyMatch(t -> t.getName().startsWith("waf-")));
        }
        await(() -> owned.stream().noneMatch(Thread::isAlive));
        assertEquals(4, app.auditStats().succeeded());
        assertEquals(0, app.auditStats().queued());
    }

    @Test void realHttpObservesRateAndBanChanges() throws Exception {
        var hits = new AtomicInteger();
        replace(json(1, RULE));
        var origin = HttpServer.create().host(HOST).port(0).handle((req, res) -> {
            hits.incrementAndGet();
            return res.sendString(Mono.just("ok"));
        }).bindNow();
        var config = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 3000, 1024, 1024);
        try (var service = open(true);
             var proxy = new ReverseProxyServer(config, List.of(new WafRequestFilterAdapter(
                     service.chain(), event -> {}, Schedulers.boundedElastic())), List.of());
             var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var req = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + proxy.port() + "/probe")).build();
            var handler = HttpResponse.BodyHandlers.ofString();
            assertEquals(200, client.send(req, handler).statusCode());
            replace(trafficPolicy(2, 1, 60));
            await(() -> service.status().version() == 2);
            assertEquals(200, client.send(req, handler).statusCode());
            assertEquals(429, client.send(req, handler).statusCode());
            replace(trafficPolicy(3, 0, 60));
            await(() -> service.status().failures() > 0);
            assertEquals(403, client.send(req, handler).statusCode());
            assertEquals(2, hits.get());
            replace(json(3, RULE));
            await(() -> service.status().version() == 3);
            assertEquals(200, client.send(req, handler).statusCode());
            assertEquals(3, hits.get());
        } finally {
            origin.disposeNow();
        }
    }

    @Test void originalRulesAndDecisions() throws Exception {
        var samples = LocalPolicy.samples();
        replace(new ObjectMapper().writeValueAsString(Map.of("version", 1, "rules", samples)));
        try (var service = open(false)) {
            assertEquals(3, service.status().enabledCount());
            var original = LocalPolicy.create();
            for (var context : List.of(request("/__ensure_demo_block__", ""), request("/?x=ENSURE_DEMO_ALERT", ""),
                    request("/sample", "ENSURE_DEMO_BLOCK"), request("/ordinary", ""))) {
                assertEquals(original.evaluate(context), service.chain().evaluate(context));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "null", "{}", "{\"version\":1}", "{\"rules\":[]}", "{\"version\":1,\"rules\":null}",
            "{\"version\":0,\"rules\":[]}", "{\"version\":1,\"version\":2,\"rules\":[]}",
            "{\"version\":1,\"rules\":[]} {}", "{\"version\":\"1\",\"rules\":[]}"})
    void invalidDocuments(String content) throws IOException {
        reject(content);
    }

    @ParameterizedTest
    @ValueSource(strings = {"ruleId","ruleName","ruleType","enabled","priority","pattern","action","riskLevel",
            "description","queryTarget","allowedIps"})
    void missingProperty(String key) throws IOException {
        var mapper = new ObjectMapper();
        var rule = mapper.readValue(RULE, com.fasterxml.jackson.databind.node.ObjectNode.class);
        rule.remove(key);
        reject(json(1, rule.toString()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"unknown\":1,\"priority\":1", "\"priority\":1,\"priority\":2",
            "\"priority\":1.5", "\"priority\":\"1\"", "\"priority\":null", "\"priority\":-1"})
    void badProperty(String fragment) throws IOException {
        reject(json(1, RULE.replace("\"priority\":1", fragment)));
    }

    @Test void invalidEnumAndFieldTypes() throws IOException {
        for (String token : List.of("\"UNDEFINED\"", "0", "\"0\"", "null")) {
            reject(json(1, RULE.replace("\"BLOCK\"", token)));
        }
        reject(json(1, RULE.replace("\"路径\"", "123")));
        reject(json(1, RULE.replace("true", "\"true\"")));
        reject(json(1, RULE.replace("[]", "[null]")));
    }

    @Test void duplicateRuleId() throws IOException {
        reject(json(1, RULE + "," + RULE));
    }

    @Test void invalidPattern() throws IOException {
        reject(json(1, RULE.replace("^/sample$", "sample+")));
    }

    @Test void tooManyRules() throws IOException {
        var list = IntStream.rangeClosed(0, RuleCompiler.MAX_RULES)
                .mapToObj(i -> RULE.replace("\"sample\"", "\"r" + i + "\"")).toList();
        reject(json(1, String.join(",", list)));
    }

    @Test void boundedReadAndUtf8() throws Exception {
        String content = json(1, RULE);
        String full = content + " ".repeat(JsonRuleLoader.MAX_FILE_BYTES - content.getBytes(UTF_8).length);
        replace(full);
        try (var service = open(false)) {
            assertEquals(1, service.status().version());
        }
        reject(full + " ");
        var bytes = content.getBytes(UTF_8);
        bytes[content.indexOf("路径")] = (byte) 0xff;
        Files.write(path, bytes);
        assertThrows(IOException.class, () -> open(false));
    }

    @Test void missingFilePreventsStartup() {
        assertThrows(IOException.class, () -> open(true));
    }

    @Test void sameTimeAndSizeButNewContent() throws Exception {
        replace(json(1, RULE));
        FileTime stamp = Files.getLastModifiedTime(path);
        try (var service = open(true)) {
            var chain = service.chain();
            Path tmp = Files.writeString(directory.resolve("tmp"), json(2, RULE.replace("BLOCK", "ALERT")));
            Files.setLastModifiedTime(tmp, stamp);
            assertEquals(Files.size(path), Files.size(tmp));
            Files.move(tmp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            await(() -> service.status().version() == 2);
            assertSame(chain, service.chain());
            assertEquals(ALERT, chain.evaluate(request("/sample", "")).action());
            assertEquals(2, service.status().successes());
            assertEquals(0, service.status().failures());
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 2})
    void staleOrEqualVersionCannotReplace(long version) throws Exception {
        replace(json(2, RULE));
        try (var service = open(true)) {
            var initial = service.status();
            replace(json(version, RULE.replace("BLOCK", "ALERT")));
            await(() -> service.status().failures() > 0);
            assertEquals(2, service.status().version());
            assertEquals(initial.lastSuccess(), service.status().lastSuccess());
            assertEquals(BLOCK, service.chain().evaluate(request("/sample", "")).action());
        }
    }

    @Test void brokenUpdateAndRecoveryStatistics() throws Exception {
        replace(json(1, RULE));
        try (var service = open(true)) {
            assertNull(service.status().lastFailure());
            assertNotNull(service.status().lastSuccess());
            replace(json(2, RULE.replace("^/sample$", "(x)+")));
            await(() -> service.status().failures() == 1);
            assertEquals(BLOCK, service.chain().evaluate(request("/sample", "")).action());
            var failed = service.status();
            assertNotNull(failed.lastFailure());
            replace(json(2, RULE.replace("true", "false")));
            await(() -> service.status().version() == 2);
            var status = service.status();
            assertEquals(0, status.enabledCount());
            assertEquals(2, status.successes());
            assertEquals(1, status.failures());
            assertEquals(failed.lastFailure(), status.lastFailure());
            assertEquals(PASS, service.chain().evaluate(request("/sample", "")).action());
        }
    }

    @Test void deletedFileAndRecovery() throws Exception {
        replace(json(1, RULE));
        try (var service = open(true)) {
            Files.delete(path);
            await(() -> service.status().failures() > 0);
            assertEquals(1, service.status().version());
            assertEquals(BLOCK, service.chain().evaluate(request("/sample", "")).action());
            replace(json(3, RULE.replace("BLOCK", "ALERT")));
            await(() -> service.status().version() == 3);
            assertEquals(ALERT, service.chain().evaluate(request("/sample", "")).action());
        }
    }

    private Set<Thread> reloadThreads() {
        var threads = new HashSet<>(Thread.getAllStackTraces().keySet());
        threads.removeIf(t -> !t.getName().equals("ensure-rule-reload") || !t.isAlive());
        return threads;
    }

    @Test void reloadDisabled() throws Exception {
        replace(json(1, RULE));
        var before = reloadThreads();
        try (var service = open(false)) {
            replace(json(2, RULE));
            LockSupport.parkNanos(MILLISECONDS.toNanos(150));
            assertEquals(before, reloadThreads());
            assertEquals(1, service.status().version());
        }
    }

    @Test void closeReleasesScheduler() throws Exception {
        replace(json(1, RULE));
        var before = reloadThreads();
        try (var service = open(true)) {
            await(() -> reloadThreads().size() > before.size());
        }
        await(() -> before.equals(reloadThreads()));
    }

    @Test void concurrentRequestsObserveOnlyCompleteVersions() throws Exception {
        String query = RULE.replace("\"sample\"", "\"query\"").replace("\"URL\"", "\"QUERY_PARAMETER\"")
                .replace("^/sample$", "tag").replace("BLOCK", "ALERT");
        replace(json(1, RULE.replace("BLOCK", "ALERT") + "," + query));
        try (var service = open(true); var workers = Executors.newFixedThreadPool(4)) {
            var chain = service.chain();
            var entered = new CountDownLatch(4);
            var jobs = IntStream.range(0, 4).mapToObj(i -> workers.submit(() -> {
                var context = request("/sample?key=tag", "");
                long start = System.nanoTime();
                boolean seenOld = false;
                do {
                    var result = chain.evaluate(context);
                    if (result.policyVersion() == 2) {
                        assertTrue(seenOld);
                        assertEquals(BLOCK, result.action());
                        assertEquals(1, result.hits().size());
                        return;
                    }
                    assertEquals(1, result.policyVersion());
                    assertEquals(ALERT, result.action());
                    assertEquals(2, result.hits().size());
                    if (!seenOld) entered.countDown();
                    seenOld = true;
                    LockSupport.parkNanos(MICROSECONDS.toNanos(100));
                } while (System.nanoTime() - start < SECONDS.toNanos(5));
                fail("未观察到新版本");
            })).toList();
            assertTrue(entered.await(3, SECONDS));
            replace(json(2, RULE.replace("^/sample$", "^/different$") + "," + query.replace("ALERT", "BLOCK")));
            for (var job : jobs) job.get(6, SECONDS);
        }
    }

    @Test void proxyChangesWithoutRestart() throws Exception {
        var hits = new AtomicInteger();
        replace(json(1, RULE.replace("^/sample$", "^/other$")));
        var origin = HttpServer.create().host(HOST).port(0).handle((req, res) -> {
            hits.incrementAndGet();
            return res.sendString(Mono.just("ok"));
        }).bindNow();
        var config = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 3000, 1024, 1024);
        try (var service = open(true);
             var proxy = new ReverseProxyServer(config, List.of(new WafRequestFilterAdapter(
                     service.chain(), event -> {}, Schedulers.boundedElastic())), List.of());
             var client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            var request = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + proxy.port() + "/sample"))
                    .timeout(java.time.Duration.ofSeconds(3)).build();
            var handler = HttpResponse.BodyHandlers.ofString();
            assertEquals("ok", client.send(request, handler).body());
            replace(json(2, RULE));
            await(() -> service.status().version() == 2);
            assertEquals(403, client.send(request, handler).statusCode());
            replace("{");
            await(() -> service.status().failures() > 0);
            assertEquals(403, client.send(request, handler).statusCode());
            assertEquals(1, hits.get());
            replace(json(3, RULE.replace("BLOCK", "ALERT")));
            await(() -> service.status().version() == 3);
            assertEquals("ok", client.send(request, handler).body());
            assertEquals(2, hits.get());
        } finally {
            origin.disposeNow();
        }
    }
}
