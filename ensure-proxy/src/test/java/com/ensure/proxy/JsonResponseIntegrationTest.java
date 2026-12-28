package com.ensure.proxy;

import com.ensure.contracts.FieldProcessingResult;
import com.ensure.contracts.TextCandidate;
import com.ensure.engine.FieldProcessor;
import com.ensure.engine.FieldResults;
import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.config.ResponsePolicy;
import com.ensure.proxy.config.RuleFileConfig;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.ensure.contracts.ProcessingStatus.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

/** 仅使用本地上游、虚构教育数据和测试处理器。 */
@Timeout(15)
class JsonResponseIntegrationTest {
    private static final String HOST = "127.0.0.1";
    private static final JsonMapper JSON = new JsonMapper();
    private static final String HIDDEN = FieldResults.HIDDEN;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    private final AtomicInteger hits = new AtomicInteger();
    private final AtomicInteger calls = new AtomicInteger();
    private DisposableServer origin;
    private ProxyApplication app;
    private String fixture;
    private ResponsePolicy example;

    @BeforeEach void setup() throws Exception {
        try (var resource = getClass().getResourceAsStream("/education.json")) {
            fixture = new String(Objects.requireNonNull(resource).readAllBytes(), UTF_8);
        }
        example = ProxyConfig.load("../config/proxy-json.example.properties").responsePolicy();
        origin = HttpServer.create().host(HOST).port(0).handle((req, res) -> {
            hits.incrementAndGet();
            var mode = req.requestHeaders().get("X-Test", "");
            res.header("Content-Type", "application/vnd.education+json; charset=\"UTF-8\"")
                    .header("Cache-Control", "public, max-age=600").header("ETag", "\"before\"")
                    .header("Last-Modified", "Mon, 01 Jan 2024 00:00:00 GMT").header("Content-MD5", "old")
                    .header("Digest", "old").header("Content-Digest", "old").header("Repr-Digest", "old")
                    .header("Accept-Ranges", "bytes");
            if (mode.equals("metadata")) res.header("Content-Encoding", "gzip");
            if (Set.of("204", "205", "304").contains(mode)) return res.status(Integer.parseInt(mode)).send();
            if (req.method().name().equals("HEAD")) return res.header("Content-Length", "123").send();
            String text = fixture;
            switch (mode) {
                case "invalid" -> text = "{\"secret\":\"林禾\"";
                case "duplicate" -> text = "{\"key\":1,\"key\":2,\"secret\":\"林禾\"}";
                case "missing" -> text = "{\"secret\":\"林禾\"}";
                case "oversize" -> text = fixture.repeat(12);
                case "plain" -> res.header("Content-Type", "text/plain");
                case "json" -> res.header("Content-Type", "application/json");
                case "double" -> res.addHeader("Content-Type", "application/json");
                case "charset" -> res.header("Content-Type", "application/json;charset=GBK");
                case "encoding" -> res.header("Content-Encoding", "gzip");
                case "partial" -> res.status(206);
                case "concurrent" -> text = fixture.replace("林禾", req.requestHeaders().get("X-Request-Id"));
            }
            byte[] bytes = text.getBytes(UTF_8);
            int split = bytes.length / 2;
            return res.sendByteArray(Flux.just(Arrays.copyOfRange(bytes, 0, split),
                    Arrays.copyOfRange(bytes, split, bytes.length)));
        }).bindNow();
    }

    @AfterEach void cleanup() {
        try {
            if (app != null) app.close();
        } finally {
            origin.disposeNow();
            client.close();
        }
    }

    private void start(ResponsePolicy policy, FieldProcessor processor) throws IOException {
        var config = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 5000, 1024, 2048,
                new RuleFileConfig(Path.of("../config/rules.json"), false, 3000), 32, policy);
        app = processor == null ? new ProxyApplication(config) : new ProxyApplication(config, (id, items) -> {
            calls.incrementAndGet();
            return processor.process(id, items);
        });
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + app.port() + path))
                .timeout(Duration.ofSeconds(7));
    }

    private HttpResponse<byte[]> get(String mode) throws Exception {
        return client.send(request("/education").header("X-Test", mode).build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    private void protectedError(HttpResponse<byte[]> response, int status) throws Exception {
        assertEquals(status, response.statusCode());
        var tree = JSON.readTree(response.body());
        assertEquals(3, tree.size());
        assertTrue(tree.hasNonNull("code") && tree.hasNonNull("message") && tree.hasNonNull("requestId"));
        assertEquals(response.headers().firstValue("X-Request-Id").orElseThrow(), tree.path("requestId").asText());
        for (var sensitive : List.of("林禾", "星河计划", "202300123456", "student@example.com", "secret")) {
            assertFalse(tree.toString().contains(sensitive));
        }
    }

    /** 测试实现只替换虚构样例，不用于生产。故意逆序返回。 */
    private static List<FieldProcessingResult> simulate(List<TextCandidate> items) {
        return items.reversed().stream().map(item -> switch (item.fieldPath()) {
            case "/data/student/studentId" -> new FieldProcessingResult(item.itemId(), REPLACE, "20********56");
            case "/data/student/email", "/data/student/name" -> new FieldProcessingResult(item.itemId(), HIDE, null);
            case "/data/projects/0/description" -> new FieldProcessingResult(item.itemId(), REPLACE, "合成说明🚀");
            default -> new FieldProcessingResult(item.itemId(), KEEP, null);
        }).toList();
    }

    @Test void realHttpWaitsForOneBatchThenRewritesBodyAndHeaders() throws Exception {
        var pending = new CompletableFuture<List<FieldProcessingResult>>();
        var ready = new CompletableFuture<List<TextCandidate>>();
        var requestId = new AtomicReference<String>();
        start(example, (id, items) -> {
            if (Schedulers.isInNonBlockingThread()) throw new IllegalStateException("处理器运行在线程限制之外");
            requestId.set(id);
            ready.complete(items);
            return pending;
        });
        var clientReply = client.sendAsync(request("/educ%61tion?id=demo").build(), HttpResponse.BodyHandlers.ofByteArray());
        var candidates = ready.get(3, SECONDS);
        assertEquals(5, candidates.size());
        assertEquals("林禾", candidates.getFirst().originalText());
        assertEquals("林禾参与尚未公开的星河计划。", candidates.get(3).originalText());
        assertFalse(clientReply.isDone());
        pending.complete(simulate(candidates));
        var reply = clientReply.get(3, SECONDS);
        assertEquals(1, calls.get());
        assertEquals(1, hits.get());
        assertEquals(200, reply.statusCode());
        var headers = reply.headers();
        assertEquals(requestId.get(), headers.firstValue("X-Request-Id").orElseThrow());
        assertEquals(reply.body().length, headers.firstValueAsLong("Content-Length").orElseThrow());
        assertEquals("private, no-store", headers.firstValue("Cache-Control").orElseThrow());
        for (String header : List.of("ETag", "Last-Modified", "Digest", "Content-MD5", "Content-Digest",
                "Repr-Digest", "Transfer-Encoding", "Accept-Ranges")) {
            assertTrue(headers.firstValue(header).isEmpty(), header);
        }
        var root = JSON.readTree(reply.body());
        assertEquals(HIDDEN, root.at("/data/student/name").textValue());
        assertEquals(HIDDEN, root.at("/data/student/email").textValue());
        assertEquals("20********56", root.at("/data/student/studentId").textValue());
        assertEquals("合成说明🚀", root.at("/data/projects/0/description").textValue());
        assertEquals("该项目已完成公开展示。", root.at("/data/projects/1/description").textValue());
        assertEquals("星河计划", root.at("/data/projects/0/name").textValue());
        assertEquals(2, root.at("/data/count").intValue());
        assertTrue(root.at("/data/active").booleanValue());
        assertTrue(root.at("/data/remark").isNull());
        assertFalse(root.toString().contains("林禾"));
    }

    @Test void standaloneProcessorHidesOnlySelectedFields() throws Exception {
        start(example, null);
        var reply = get("json");
        assertEquals(200, reply.statusCode());
        var root = JSON.readTree(reply.body());
        for (var path : example.routes().get("/education")) assertEquals(HIDDEN, root.at(path).textValue());
        assertEquals("星河计划", root.at("/data/projects/0/name").textValue());
    }

    @Test void explicitHideModeCoversFailedItemsWithoutExposingInput() throws Exception {
        var policy = new ResponsePolicy(true, example.routes(), 32, 500, 20, 256, 1024, 2000, FieldResults.FailureMode.HIDE);
        start(policy, (id, items) -> CompletableFuture.completedFuture(items.stream()
                .map(item -> new FieldProcessingResult(item.itemId(), FAILED, item.originalText())).toList()));
        var reply = get("json");
        assertEquals(200, reply.statusCode());
        var tree = JSON.readTree(reply.body());
        for (String path : policy.routes().get("/education")) assertEquals(HIDDEN, tree.at(path).textValue());
        assertFalse(tree.toString().contains("林禾"));
    }

    @Test void headEncodingDescribesAbsentRepresentation() throws Exception {
        start(example, (id, items) -> new CompletableFuture<>());
        var reply = client.send(request("/education").header("X-Test", "metadata")
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, reply.statusCode());
        assertEquals(0, reply.body().length);
        assertTrue(reply.headers().firstValue("Content-Encoding").isEmpty());
        assertEquals(0, calls.get());
    }

    @Test void unprotectedRouteKeepsOriginalBytesAndHeaders() throws Exception {
        start(example, (id, items) -> new CompletableFuture<>());
        var reply = client.send(request("/public?path=/education").build(), HttpResponse.BodyHandlers.ofByteArray());
        assertArrayEquals(fixture.getBytes(UTF_8), reply.body());
        assertEquals("\"before\"", reply.headers().firstValue("ETag").orElseThrow());
        assertEquals(0, calls.get());
    }

    @Test void disabledFilterNeverCallsProcessor() throws Exception {
        start(ResponsePolicy.OFF, (id, items) -> new CompletableFuture<>());
        assertArrayEquals(fixture.getBytes(UTF_8), get("json").body());
        assertEquals(0, calls.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"invalid", "missing", "duplicate", "plain", "charset", "encoding", "oversize", "double", "partial"})
    void failsClosedBeforeCallingProcessor(String mode) throws Exception {
        start(example, (id, items) -> CompletableFuture.completedFuture(simulate(items)));
        protectedError(get(mode), 502);
        assertEquals(0, calls.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"failed", "missing", "unknown", "duplicate", "null", "exception", "expanded"})
    void processorFailuresCannotExposeOriginal(String mode) throws Exception {
        start(example, (id, items) -> {
            var results = new ArrayList<>(simulate(items));
            var first = results.getFirst();
            switch (mode) {
                case "failed" -> results.set(0, new FieldProcessingResult(first.itemId(), FAILED, null));
                case "missing" -> results.removeLast();
                case "unknown" -> results.set(0, new FieldProcessingResult("unknown", KEEP, null));
                case "duplicate" -> results.set(1, first);
                case "null" -> { return CompletableFuture.completedFuture(null); }
                case "exception" -> { return CompletableFuture.failedFuture(new IOException("林禾 secret")); }
                case "expanded" -> results.set(0, new FieldProcessingResult(first.itemId(), REPLACE, "扩".repeat(900)));
            }
            return CompletableFuture.completedFuture(results);
        });
        protectedError(get("json"), 502);
        assertEquals(1, calls.get());
    }

    @Test void timeoutCancelsWorkAndNeverReturnsOriginal() throws Exception {
        var pending = new CompletableFuture<List<FieldProcessingResult>>();
        var policy = new ResponsePolicy(true, example.routes(), 32, 500, 20, 256, 1024, 250, FieldResults.FailureMode.ERROR);
        start(policy, (id, items) -> pending);
        var reply = get("json");
        protectedError(reply, 504);
        assertEquals("TIMEOUT", JSON.readTree(reply.body()).get("code").textValue());
        assertEquals(1, calls.get());
        assertTrue(pending.isCancelled());
        assertFalse(pending.complete(List.of()));
    }

    @Test void clientDisconnectCancelsPendingBatch() throws Exception {
        var pending = new CompletableFuture<List<FieldProcessingResult>>();
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        pending.whenComplete((value, error) -> { if (pending.isCancelled()) cancelled.countDown(); });
        start(example, (id, items) -> {
            started.countDown();
            return pending;
        });
        try (var socket = new Socket(HOST, app.port())) {
            socket.getOutputStream().write("GET /education HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(UTF_8));
            assertTrue(started.await(3, SECONDS));
            assertEquals(0, socket.getInputStream().available());
        }
        assertTrue(cancelled.await(1, SECONDS), "应在 2 秒处理超时之前随断连取消");
    }

    @ParameterizedTest
    @ValueSource(strings = {"HEAD", "204", "205", "304"})
    void bodylessDoesNotInvokeProcessor(String mode) throws Exception {
        start(example, (id, items) -> new CompletableFuture<>());
        var reply = mode.equals("HEAD") ? client.send(request("/education")
                .method("HEAD", HttpRequest.BodyPublishers.noBody()).build(), HttpResponse.BodyHandlers.ofByteArray())
                : get(mode);
        assertEquals(mode.equals("HEAD") ? 200 : Integer.parseInt(mode), reply.statusCode());
        assertEquals(0, reply.body().length);
        assertEquals(0, calls.get());
        assertTrue(reply.headers().firstValue("ETag").isEmpty());
        assertEquals("private, no-store", reply.headers().firstValue("Cache-Control").orElseThrow());
    }

    @Test void requestRuleBlockIsNotTreatedAsUpstreamJson() throws Exception {
        var policy = new ResponsePolicy(true, Map.of("/__ensure_demo_block__", List.of("/secret")),
                10, 500, 1, 100, 100, 1000, FieldResults.FailureMode.ERROR);
        start(policy, (id, items) -> new CompletableFuture<>());
        var reply = client.send(request("/__ensure_demo_block__").build(), HttpResponse.BodyHandlers.ofByteArray());
        protectedError(reply, 403);
        assertEquals("BLOCKED", JSON.readTree(reply.body()).get("code").asText());
        assertEquals(0, hits.get());
        assertEquals(0, calls.get());
    }

    @Test void concurrentResponsesKeepSeparateTreesAndIds() throws Exception {
        var seen = ConcurrentHashMap.<String>newKeySet();
        var batches = new ConcurrentHashMap<String, CompletableFuture<List<FieldProcessingResult>>>();
        var allStarted = new CountDownLatch(12);
        var inputs = new ConcurrentHashMap<String, List<TextCandidate>>();
        start(example, (id, items) -> {
            var future = new CompletableFuture<List<FieldProcessingResult>>();
            batches.put(id, future);
            inputs.put(id, items);
            items.forEach(item -> seen.add(item.itemId()));
            allStarted.countDown();
            return future;
        });
        var replies = new ArrayList<CompletableFuture<HttpResponse<byte[]>>>();
        for (int i = 0; i < 12; i++) {
            replies.add(client.sendAsync(request("/education").header("X-Test", "concurrent").build(),
                    HttpResponse.BodyHandlers.ofByteArray()));
        }
        assertTrue(allStarted.await(3, SECONDS));
        assertEquals(60, seen.size());
        batches.forEach((id, pending) -> {
            var items = inputs.get(id);
            assertEquals(id, items.getFirst().originalText());
            pending.complete(items.stream().map(item -> new FieldProcessingResult(
                    item.itemId(), REPLACE, "processed-" + id)).toList());
        });
        for (var future : replies) {
            var reply = future.get(3, SECONDS);
            var id = reply.headers().firstValue("X-Request-Id").orElseThrow();
            assertEquals(200, reply.statusCode());
            assertEquals("processed-" + id, JSON.readTree(reply.body()).at("/data/student/name").textValue());
        }
        assertEquals(12, calls.get());
    }
}
