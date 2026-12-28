package com.ensure.proxy;

import com.ensure.contracts.SecurityAction;
import com.ensure.contracts.SecurityEvent;
import com.ensure.contracts.RuleType;
import com.ensure.engine.RuleRepository;
import com.ensure.engine.SecurityFilterChain;
import com.ensure.engine.ratelimit.*;
import com.ensure.proxy.audit.AsyncAuditPublisher;
import com.ensure.proxy.config.LocalPolicy;
import com.ensure.proxy.filter.WafRequestFilterAdapter;
import reactor.core.scheduler.Schedulers;
import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.context.ProxyResponse;
import com.ensure.proxy.filter.RequestFilter;
import com.ensure.proxy.filter.ResponseFilter;
import com.ensure.proxy.server.ReverseProxyServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.ByteArrayInputStream;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.IntStream;

import static java.net.http.HttpRequest.BodyPublishers.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Timeout(15)
class ReverseProxyTest {
    private static final String HOST = "127.0.0.1";
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(3)).build();
    private final AtomicInteger hits = new AtomicInteger();
    private DisposableServer origin;
    private ReverseProxyServer proxy;

    @BeforeAll
    void startOrigin() {
        origin = HttpServer.create().host(HOST).port(0).handle((req, res) -> {
            hits.incrementAndGet();
            res.header("X-Method", req.method().name());
            res.header("X-Peer-Port", "" + req.remoteAddress().getPort());
            return switch (req.uri()) {
                case "/echo" -> {
                    if (req.requestHeaders().contains("Content-Type")) {
                        res.header("Content-Type", req.requestHeaders().get("Content-Type"));
                    }
                    yield res.sendByteArray(req.receive().asByteArray());
                }
                case "/headers" -> res.header("Connection", "keep-alive, X-Strip")
                        .header("X-Strip", "hidden").addHeader("Set-Cookie", "a=1").addHeader("Set-Cookie", "b=2")
                        .sendString(Mono.just(req.requestHeaders().get("Host") + "|"
                                + req.requestHeaders().get("Accept-Encoding") + "|"
                                + req.requestHeaders().get("X-Keep") + "|" + req.requestHeaders().get("X-Strip")));
                case "/head" -> res.header("Content-Length", "37").send();
                case "/404", "/500" -> res.status(Integer.parseInt(req.uri().substring(1))).sendString(Mono.just("status"));
                case "/empty" -> res.status(204).send();
                case "/slow" -> Mono.never();
                case "/id" -> res.sendString(Mono.just(req.requestHeaders().get("X-Request-Id")));
                case "/oversize" -> res.sendString(Flux.just("a".repeat(80), "b".repeat(49)));
                case "/encoded" -> res.header("Content-Encoding", "gzip").sendString(Mono.just("unsupported"));
                case "/private" -> res.header("ETag", "old").sendString(Mono.just("original"));
                case "/redirect" -> res.status(302).header("Location", "/private").send();
                default -> res.sendString(Mono.just(req.uri()));
            };
        }).bindNow();
    }

    @AfterEach
    void stopProxy() {
        if (proxy != null) proxy.close();
    }

    @AfterAll
    void stopOrigin() {
        client.close();
        origin.disposeNow();
    }

    private void start(int upstream, int timeout, List<RequestFilter> requests, List<ResponseFilter> responses) {
        proxy = new ReverseProxyServer(new ProxyConfig(HOST, 0, HOST, upstream, 1000, timeout, 64, 128),
                requests, responses);
    }

    private void start() {
        start(origin.port(), 3000, List.of(), List.of());
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + proxy.port() + path))
                .timeout(Duration.ofSeconds(6));
    }

    private HttpResponse<String> send(HttpRequest.Builder builder) throws Exception {
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString(UTF_8));
    }

    private void checkError(HttpResponse<String> result, int status, String code) {
        assertEquals(status, result.statusCode(), result.body());
        assertTrue(result.headers().firstValue("Content-Type").orElseThrow().startsWith("application/json"));
        String id = result.headers().firstValue("X-Request-Id").orElseThrow();
        assertEquals(UUID.fromString(id).toString(), id);
        assertTrue(result.body().matches("\\{\"code\":\"" + code + "\",\"message\":\"[a-zA-Z ]+\",\"requestId\":\"" + id + "\"}"),
                result.body());
    }

    @ParameterizedTest
    @ValueSource(strings = {"/hello", "/a%2Fb?q=A%20B+z&empty=", "/items?k=1&k=2&k=3", "//double/path?q=1"})
    void rawGet(String path) throws Exception {
        start();
        var result = send(request(path));
        assertEquals(200, result.statusCode());
        assertEquals(path, result.body());
        assertEquals("GET", result.headers().firstValue("X-Method").orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"})
    void methodAndJson(String method) throws Exception {
        start();
        String json = "{\"value\":\"test\"}";
        var result = send(request("/echo").header("Content-Type", "application/json").method(method, ofString(json)));
        assertEquals(json, result.body());
        assertEquals(method, result.headers().firstValue("X-Method").orElseThrow());
        assertEquals("application/json", result.headers().firstValue("Content-Type").orElseThrow());
        assertEquals(json.length(), result.headers().firstValueAsLong("Content-Length").orElseThrow());
        assertTrue(result.headers().firstValue("Transfer-Encoding").isEmpty());
    }

    @Test
    void utf8ChunkedAtLimit() throws Exception {
        start();
        String body = "合成数据".repeat(5) + "🙂";
        assertEquals(64, body.getBytes(UTF_8).length);
        var result = send(request("/echo").header("Content-Type", "text/plain; charset=utf-8")
                .POST(ofInputStream(() -> new ByteArrayInputStream(body.getBytes(UTF_8)))));
        assertEquals(body, result.body());
        assertEquals(64, result.headers().firstValueAsLong("Content-Length").orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 500})
    void statusIsForwarded(int code) throws Exception {
        start();
        var result = send(request("/" + code));
        assertEquals(code, result.statusCode());
        assertEquals("status", result.body());
    }

    @Test
    void emptyResponse() throws Exception {
        start();
        var result = send(request("/empty"));
        assertEquals(204, result.statusCode());
        assertEquals("", result.body());
        assertFalse(result.headers().firstValue("Content-Length").isPresent());
    }

    @Test
    void headPreservesRepresentationLength() throws Exception {
        start();
        var result = send(request("/head").method("HEAD", noBody()));
        assertEquals(200, result.statusCode());
        assertEquals("", result.body());
        assertEquals("HEAD", result.headers().firstValue("X-Method").orElseThrow());
        assertEquals(37, result.headers().firstValueAsLong("Content-Length").orElseThrow());
    }

    @Test
    void redirectIsNotFollowed() throws Exception {
        start();
        var result = send(request("/redirect"));
        assertEquals(302, result.statusCode());
        assertEquals("/private", result.headers().firstValue("Location").orElseThrow());
    }

    @Test
    void fixedLengthOverflow() throws Exception {
        start();
        checkError(send(request("/echo").POST(ofString("x".repeat(65)))), 413, "REQUEST_SIZE");
    }

    @Test
    void chunkedOverflow() throws Exception {
        start();
        checkError(send(request("/echo").POST(ofByteArrays(List.of(new byte[32], new byte[33])))), 413, "REQUEST_SIZE");
    }

    @Test
    void upstreamOverflow() throws Exception {
        start();
        checkError(send(request("/oversize")), 502, "RESPONSE_SIZE");
    }

    @Test
    void upstreamRefused() throws Exception {
        int unused;
        try (var socket = new ServerSocket(0, 1, InetAddress.getByName(HOST))) {
            unused = socket.getLocalPort();
        }
        start(unused, 3000, List.of(), List.of());
        checkError(send(request("/")), 502, "UPSTREAM");
    }

    @Test
    void upstreamTimeout() throws Exception {
        start(origin.port(), 300, List.of(), List.of());
        checkError(send(request("/slow")), 504, "TIMEOUT");
    }

    @Test
    void unsupportedEncodings() throws Exception {
        start();
        checkError(send(request("/encoded")), 502, "UPSTREAM_ENCODING");
        checkError(send(request("/echo").header("Content-Encoding", "br").POST(ofString("data"))), 415, "ENCODING");
    }

    @Test
    void unsupportedMethod() throws Exception {
        start();
        var result = send(request("/").method("TRACE", noBody()));
        checkError(result, 405, "METHOD");
        assertTrue(result.headers().firstValue("Allow").orElseThrow().contains("PATCH"));
    }

    private String raw(String line, String headers) throws Exception {
        try (var socket = new Socket(HOST, proxy.port())) {
            socket.setSoTimeout(4000);
            String message = line + " HTTP/1.1\r\nHost: invalid.example\r\nConnection: close, X-Strip\r\n"
                    + headers + "\r\n";
            socket.getOutputStream().write(message.getBytes(StandardCharsets.US_ASCII));
            return new String(socket.getInputStream().readAllBytes(), UTF_8);
        }
    }

    @Test
    void hostHopHeadersAndRepeatedCookies() throws Exception {
        start();
        String response = raw("GET /headers", "X-Strip: private\r\nX-Keep: ok\r\nAccept-Encoding: gzip\r\n");
        assertTrue(response.endsWith(HOST + ":" + origin.port() + "|identity|ok|null"), response);
        assertFalse(response.toLowerCase(Locale.ROOT).contains("x-strip"));
        assertEquals(2, response.lines().filter(line -> line.toLowerCase(Locale.ROOT).startsWith("set-cookie:")).count());
    }

    @Test
    void rejectForwardProxyAndUpgrade() throws Exception {
        start();
        int before = hits.get();
        assertTrue(raw("GET http://127.0.0.1:1/test", "").startsWith("HTTP/1.1 400"));
        assertTrue(raw("CONNECT 127.0.0.1:1", "").startsWith("HTTP/1.1 405"));
        assertTrue(raw("GET /", "Upgrade: websocket\r\n").startsWith("HTTP/1.1 400"));
        assertEquals(before, hits.get());
    }

    @Test
    void firstExcessReturns429SubsequentBanStopsOriginAndExpires() throws Exception {
        var time = new AtomicLong();
        var rate = new RateLimitPolicy(true, 30, 1, RateLimitPolicy.Scope.IP_ROUTE, 10, Map.of("/sample", "sample"));
        var ban = new BanPolicy(true, 60, 3600, 86400, 10);
        var chain = SecurityFilterChain.standard(new RuleRepository(5, List.of(), rate, ban, time::get));
        var events = new CopyOnWriteArrayList<SecurityEvent>();
        var adapter = new WafRequestFilterAdapter(chain, events::add, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter), List.of());
        int before = hits.get();
        assertEquals(200, send(request("/sample?q=one")).statusCode());
        var limited = send(request("/sample?q=two"));
        checkError(limited, 429, "RATE_LIMITED");
        assertEquals("60", limited.headers().firstValue("Retry-After").orElseThrow());
        checkError(send(request("/other")), 403, "BANNED");
        assertEquals(before + 1, hits.get());
        assertEquals(1, adapter.stats().activeBans());
        time.set(SECONDS.toNanos(60));
        adapter.cleanup();
        assertEquals(0, adapter.stats().windowKeys());
        assertEquals(0, adapter.stats().activeBans());
        assertEquals(200, send(request("/sample")).statusCode());
        assertEquals(List.of(SecurityEvent.Type.RATE_LIMITED, SecurityEvent.Type.IP_BANNED,
                SecurityEvent.Type.IP_UNBANNED), events.stream().map(SecurityEvent::eventType).toList());
        assertEquals(60, events.get(1).banDurationSeconds());
        assertEquals("sample", events.getFirst().routeId());
        assertTrue(events.stream().allMatch(event -> event.policyVersion() == 5));
        assertFalse(events.toString().contains(HOST));
        assertFalse(events.toString().contains("q="));
        assertEquals(4, adapter.stats().total());
        assertEquals(2, adapter.stats().forwarded());
        assertEquals(1, adapter.stats().bannedRequests());
        assertEquals(1, adapter.stats().cumulativeBans());
        assertEquals(1, adapter.stats().rateLimited());
        checkError(send(request("/sample")), 429, "RATE_LIMITED");
        assertTrue(adapter.unban(HOST));
        assertFalse(adapter.unban(HOST));
        assertEquals(SecurityEvent.Type.IP_UNBANNED, events.getLast().eventType());
        assertEquals(2, adapter.stats().cumulativeBans());
    }

    @Test
    void smallUpstreamBodyLimitPreservesLocalSecurityResponses() throws Exception {
        var rate = new RateLimitPolicy(true, 30, 1, RateLimitPolicy.Scope.IP, 1, Map.of());
        var ban = new BanPolicy(true, 60, 3600, 86400, 1);
        var chain = SecurityFilterChain.standard(new RuleRepository(1, List.of(), rate, ban, () -> 0L));
        var adapter = new WafRequestFilterAdapter(chain, event -> {}, Schedulers.boundedElastic());
        proxy = new ReverseProxyServer(new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 3000, 64, 1),
                List.of(adapter), List.of());
        checkError(send(request("/oversize")), 502, "RESPONSE_SIZE");
        var result = send(request("/"));
        checkError(result, 429, "RATE_LIMITED");
        assertEquals("60", result.headers().firstValue("Retry-After").orElseThrow());
        checkError(send(request("/")), 403, "BANNED");
    }

    @Test
    void rewrittenLocalErrorIsSubjectToBodyLimit() throws Exception {
        var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), event -> {}, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter),
                List.of((exchange, reply) -> Mono.just(reply.withBody(new byte[129]))));
        checkError(send(request("/__ensure_demo_block__")), 502, "RESPONSE_SIZE");
    }

    @Test
    void roundsRetryAfterUpWithoutBan() throws Exception {
        var time = new AtomicLong();
        var rate = new RateLimitPolicy(true, 30, 1, RateLimitPolicy.Scope.IP, 1, Map.of());
        var chain = SecurityFilterChain.standard(new RuleRepository(1, List.of(), rate, BanPolicy.OFF, time::get));
        var adapter = new WafRequestFilterAdapter(chain, event -> {}, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter), List.of());
        assertEquals(200, send(request("/")).statusCode());
        time.set(SECONDS.toNanos(30) - 1);
        var result = send(request("/different"));
        checkError(result, 429, "RATE_LIMITED");
        assertEquals("1", result.headers().firstValue("Retry-After").orElseThrow());
        time.incrementAndGet();
        assertEquals(200, send(request("/")).statusCode());
    }

    @Test
    void saturatedAuditDoesNotDelayProxyOrChangeRules() throws Exception {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var audit = new AsyncAuditPublisher(1, event -> {
            entered.countDown();
            try {
                release.await();
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            }
        });
        try (audit) {
            var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), audit, Schedulers.boundedElastic());
            start(origin.port(), 3000, List.of(adapter), List.of());
            try {
                assertEquals(200, send(request("/?k=ENSURE_DEMO_ALERT")).statusCode());
                assertTrue(entered.await(2, SECONDS));
                assertEquals(200, send(request("/?k=ENSURE_DEMO_ALERT")).statusCode());
                checkError(send(request("/__ensure_demo_block__")), 403, "BLOCKED");
                assertEquals(200, send(request("/?k=ENSURE_DEMO_ALERT")).statusCode());
                assertEquals(1, audit.stats().queued());
                assertEquals(2, audit.stats().dropped());
                assertEquals(3, adapter.stats().ruleAlerts());
                assertEquals(1, adapter.stats().ruleBlocks());
                assertEquals(3, adapter.stats().forwarded());
            } finally {
                release.countDown();
            }
        }
        assertEquals(2, audit.stats().succeeded());
        assertEquals(0, audit.stats().queued());
    }

    @Test
    void failedAlertDoesNotChangeForwarding() throws Exception {
        int before = hits.get();
        var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), event -> {
            throw new IllegalStateException("sensitive-publisher-detail");
        }, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter), List.of());
        assertEquals(200, send(request("/?k=ENSURE_DEMO_ALERT")).statusCode());
        assertEquals(1, adapter.publicationFailures());
        assertEquals(before + 1, hits.get());
    }

    @Test
    void failedBlockPublicationStillDeniesAccess() throws Exception {
        int before = hits.get();
        var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), event -> {
            throw new IllegalStateException("sensitive-publisher-detail");
        }, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter), List.of());
        checkError(send(request("/__ensure_demo_block__")), 403, "BLOCKED");
        checkError(send(request("/__ensure_demo_block__")), 403, "BLOCKED");
        assertEquals(2, adapter.publicationFailures());
        assertEquals(before, hits.get());
    }

    @Test
    void failedPublicationDoesNotCancelBlockOrNextEvent() throws Exception {
        int before = hits.get();
        var attempted = new CopyOnWriteArrayList<SecurityAction>();
        var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), event -> {
            attempted.add(event.action());
            if (event.action() == SecurityAction.ALERT) throw new IllegalArgumentException("sensitive-publisher-detail");
        }, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter), List.of());
        checkError(send(request("/?k=ENSURE_DEMO_ALERT").header("Content-Type", "text/plain")
                .POST(ofString("ENSURE_DEMO_BLOCK"))), 403, "BLOCKED");
        assertEquals(List.of(SecurityAction.ALERT, SecurityAction.BLOCK), attempted);
        assertEquals(1, adapter.publicationFailures());
        assertEquals(before, hits.get());
    }

    @Test
    void wafForwardsOriginalForm() throws Exception {
        int before = hits.get();
        var events = new CopyOnWriteArrayList<SecurityEvent>();
        var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), events::add, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter), List.of());
        String raw = "k=%E6%A0%87%E8%AE%B0&k=a+b%26c";
        var result = send(request("/echo").header("Content-Type", "application/x-www-form-urlencoded")
                .POST(ofString(raw)));
        assertEquals(200, result.statusCode());
        assertEquals(raw, result.body());
        assertEquals(before + 1, hits.get());
        assertTrue(events.isEmpty());
    }

    @Test
    void wafAlertContinuesOffEventLoop() throws Exception {
        int before = hits.get();
        var events = new CopyOnWriteArrayList<SecurityEvent>();
        var threads = new CopyOnWriteArrayList<String>();
        var workers = Schedulers.newBoundedElastic(1, 4, "waf-test");
        try {
            var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), event -> {
                threads.add(Thread.currentThread().getName());
                events.add(event);
            }, workers);
            start(origin.port(), 3000, List.of(adapter), List.of());
            String uri = "/sample?k=safe&k=ENSURE_DEMO_ALERT";
            var result = send(request(uri));
            assertEquals(uri, result.body());
            assertEquals(before + 1, hits.get());
            assertEquals(1, events.size());
            var event = events.getFirst();
            assertEquals(result.headers().firstValue("X-Request-Id").orElseThrow(), event.requestId());
            assertEquals(SecurityAction.ALERT, event.action());
            assertEquals(RuleType.QUERY_PARAMETER, event.ruleType());
            assertEquals(1, event.policyVersion());
            assertNotNull(event.eventId());
            assertNotNull(event.timestamp());
            assertTrue(threads.getFirst().startsWith("waf-test"));
        } finally {
            workers.dispose();
        }
    }

    @Test
    void wafBlocksBeforeOriginAndPublishesSafeEvents() throws Exception {
        var events = new CopyOnWriteArrayList<SecurityEvent>();
        int before = hits.get();
        var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), events::add, Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter, (ex, body) -> Mono.error(new IllegalStateException())), List.of());
        var result = send(request("/sample?k=ENSURE_DEMO_ALERT&secret=synthetic")
                .header("Authorization", "Bearer synthetic").header("Cookie", "test=synthetic")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(ofString("{\"message\":\"ENSURE_DEMO_BLOCK synthetic\"}")));
        checkError(result, 403, "BLOCKED");
        assertEquals(before, hits.get());
        assertEquals(List.of(SecurityAction.ALERT, SecurityAction.BLOCK),
                events.stream().map(SecurityEvent::action).toList());
        assertNotEquals(events.getFirst().eventId(), events.getLast().eventId());
        assertEquals(events.getFirst().requestId(), events.getLast().requestId());
        assertEquals("demo-body", events.getLast().ruleId());
        for (String sensitive : List.of("synthetic", "ENSURE_DEMO", "Authorization", "Cookie", HOST)) {
            assertFalse(events.toString().contains(sensitive));
            assertFalse(result.body().contains(sensitive));
        }
        assertFalse(result.body().contains("demo-body"));
    }

    @Test
    void wafRejectsUndecodableInputsWithoutForwarding() throws Exception {
        int before = hits.get();
        var adapter = new WafRequestFilterAdapter(LocalPolicy.create(), event -> fail(), Schedulers.boundedElastic());
        start(origin.port(), 3000, List.of(adapter), List.of());
        checkError(send(request("/echo").header("Content-Type", "text/plain; charset=nonexistent")
                .POST(ofString("sample"))), 400, "INVALID_INPUT");
        assertEquals(before, hits.get());
    }

    @Test
    void asynchronousFilterCannotChangeForwardedBytes() throws Exception {
        start(origin.port(), 3000, List.of((ex, bytes) -> Mono.fromRunnable(() -> bytes[0] = 0),
                (ex, bytes) -> Mono.delay(Duration.ofMillis(5)).flatMap(n ->
                        bytes[0] == 'a' ? Mono.empty() : Mono.just(ProxyResponse.text(403, "changed")))), List.of());
        var result = send(request("/echo").POST(ofString("abc")));
        assertEquals(200, result.statusCode());
        assertEquals("abc", result.body());
    }

    @Test
    void shortCircuit() throws Exception {
        int before = hits.get();
        start(origin.port(), 3000, List.of(
                (ex, bytes) -> Mono.just(ProxyResponse.text(403, new String(bytes, UTF_8))),
                (ex, bytes) -> Mono.error(new IllegalStateException())), List.of());
        var result = send(request("/").POST(ofString("stopped")));
        assertEquals(403, result.statusCode());
        assertEquals("stopped", result.body());
        assertEquals(before, hits.get());
    }

    @Test
    void rewriteAndRecalculate() throws Exception {
        start(origin.port(), 3000, List.of(), List.of((ex, res) -> Mono.just(res.withBody("改写".getBytes(UTF_8)))));
        var result = send(request("/private"));
        assertEquals("改写", result.body());
        assertEquals(6, result.headers().firstValueAsLong("Content-Length").orElseThrow());
        assertTrue(result.headers().firstValue("ETag").isEmpty());
    }

    @Test
    void sequentialFilters() throws Exception {
        var order = new CopyOnWriteArrayList<String>();
        start(origin.port(), 3000, List.of(
                (ex, bytes) -> Mono.delay(Duration.ofMillis(20)).doOnNext(n -> order.add("A")).then(Mono.empty()),
                (ex, bytes) -> { order.add("B"); return Mono.empty(); }),
                List.of((ex, res) -> { order.add("C"); return Mono.just(res.withBody(new byte[]{65})); },
                        (ex, res) -> { order.add("D"); return Mono.just(res); }));
        assertEquals("A", send(request("/private")).body());
        assertEquals(List.of("A", "B", "C", "D"), order);
    }

    @Test
    void replacesClientRequestIdOnBothHops() throws Exception {
        start();
        var result = send(request("/id").header("X-Request-Id", "client-supplied"));
        String id = result.headers().firstValue("X-Request-Id").orElseThrow();
        assertEquals(UUID.fromString(id).toString(), id);
        assertEquals(id, result.body());
    }

    @Test
    void concurrentContexts() {
        start(origin.port(), 5000, List.of((ex, bytes) -> {
            ex.attributes.put("tag", ex.requestHeaders.get("X-Tag") + ":" + ex.requestId);
            return Mono.empty();
        }), List.of((ex, res) -> Mono.delay(Duration.ofMillis(10)).map(n ->
                ProxyResponse.text(ex.responseStatus, ex.clientIp + ":" + ex.attributes.get("tag")))));
        var ids = ConcurrentHashMap.<String>newKeySet();
        var tasks = IntStream.range(0, 32).mapToObj(i -> client.sendAsync(request("/" + i)
                        .header("X-Tag", "" + i).header("X-Request-Id", "forged")
                        .header("X-Forwarded-For", "192.0.2.1").build(), HttpResponse.BodyHandlers.ofString())
                .thenAccept(result -> {
                    String id = result.headers().firstValue("X-Request-Id").orElseThrow();
                    assertTrue(ids.add(id));
                    assertEquals(HOST + ":" + i + ":" + id, result.body());
                })).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(tasks).join();
        assertEquals(32, ids.size());
    }

    @Test
    void pendingFilterCommitsNothing() throws Exception {
        var entered = new CountDownLatch(1);
        var release = Sinks.<String>one();
        start(origin.port(), 4000, List.of(), List.of((ex, res) -> {
            entered.countDown();
            return release.asMono().map(text -> res.withBody(text.getBytes(UTF_8)));
        }));
        // ofInputStream 收到响应头即完成，因此这里还可以检测是否提交了响应头。
        var pending = client.sendAsync(request("/private").build(), HttpResponse.BodyHandlers.ofInputStream());
        try {
            assertTrue(entered.await(3, SECONDS));
            assertThrows(TimeoutException.class, () -> pending.get(150, TimeUnit.MILLISECONDS));
        } finally {
            release.tryEmitValue("filtered");
        }
        try (var stream = pending.get(3, SECONDS).body()) {
            assertEquals("filtered", new String(stream.readAllBytes(), UTF_8));
        }
    }

    @Test
    void filterTimeoutDoesNotLeakOrCommitTwice() throws Exception {
        var cancelled = new CountDownLatch(1);
        start(origin.port(), 500, List.of(), List.of((ex, res) ->
                Mono.<ProxyResponse>never().doOnCancel(cancelled::countDown)));
        var result = raw("GET /private", "");
        assertTrue(result.startsWith("HTTP/1.1 504"), result);
        assertEquals(1, result.split("HTTP/1.1", -1).length - 1);
        assertFalse(result.contains("original"));
        assertTrue(cancelled.await(2, SECONDS));
    }

    @Test
    void clientDisconnectCancelsAsyncFilter() throws Exception {
        var entered = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        start(origin.port(), 5000, List.of(), List.of((ex, res) -> Mono.<ProxyResponse>never()
                .doOnSubscribe(s -> entered.countDown()).doOnCancel(cancelled::countDown)));
        try (var socket = new Socket(HOST, proxy.port())) {
            socket.getOutputStream().write("GET /private HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(UTF_8));
            assertTrue(entered.await(3, SECONDS));
        }
        assertTrue(cancelled.await(2, SECONDS));
    }

    @Test
    void internalFailureIsSanitized() throws Exception {
        start(origin.port(), 3000, List.of((ex, bytes) -> { throw new IllegalStateException("private"); }), List.of());
        checkError(send(request("/private")), 500, "INTERNAL");
    }

    @Test
    void shutdownDrainsPendingResponse() throws Exception {
        var entered = new CountDownLatch(1);
        var release = Sinks.<String>one();
        start(origin.port(), 4000, List.of(), List.of((ex, res) -> {
            entered.countDown();
            return release.asMono().map(text -> res.withBody(text.getBytes(UTF_8)));
        }));
        var pending = client.sendAsync(request("/private").build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(entered.await(3, SECONDS));
        var closing = CompletableFuture.runAsync(proxy::close);
        try {
            proxy.awaitClose();
            assertFalse(closing.isDone());
        } finally {
            release.tryEmitValue("final");
        }
        assertEquals("final", pending.get(3, SECONDS).body());
        closing.get(3, SECONDS);
    }

    @Test
    void reuseAndShutdown() throws Exception {
        start();
        var first = send(request("/"));
        var second = send(request("/"));
        assertEquals(first.headers().firstValue("X-Peer-Port").orElseThrow(),
                second.headers().firstValue("X-Peer-Port").orElseThrow());
        int port = proxy.port();
        proxy.close();
        assertThrows(ConnectException.class, () -> {
            try (var socket = new Socket()) { socket.connect(new InetSocketAddress(HOST, port), 2000); }
        });
    }
}
