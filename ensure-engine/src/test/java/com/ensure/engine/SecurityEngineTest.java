package com.ensure.engine;

import com.ensure.contracts.*;
import com.ensure.contracts.SecurityRule.QueryTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.Charset;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.IntStream;

import static com.ensure.contracts.RuleType.*;
import static com.ensure.contracts.SecurityAction.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class SecurityEngineTest {
    private static final String IP_ADDRESS = "192.0.2.10";

    private static SecurityRule rule(String id, RuleType type, String text, SecurityAction action) {
        return new SecurityRule(id, id, type, true, 1, text, action, RiskLevel.MEDIUM, "合成样本");
    }

    private static SecurityRule ipWithException() {
        return new SecurityRule("group", "合成网段", IP, true, 0, "192.0.2.*", BLOCK, RiskLevel.HIGH,
                "", QueryTarget.BOTH, Set.of(IP_ADDRESS));
    }

    private static SecurityRule query(QueryTarget target, String pattern) {
        return new SecurityRule("query", "参数", QUERY_PARAMETER, true, 1, pattern, BLOCK,
                RiskLevel.HIGH, "", target, Set.of());
    }

    private static SecurityRequestContext request(String uri) {
        return new SecurityRequestContext("sample", IP_ADDRESS, "GET", uri,
                Map.of("USER-AGENT", List.of("client", "marker-agent")), new byte[0]);
    }

    private static SecurityDecision evaluate(SecurityRequestContext context, SecurityRule... rules) {
        return SecurityFilterChain.standard(new RuleRepository(1, List.of(rules))).evaluate(context);
    }

    @Test void pass() {
        assertEquals(PASS, evaluate(request("/ok"), rule("path", URL, "marker", BLOCK)).action());
    }

    @Test void ipBlock() {
        assertEquals(BLOCK, evaluate(request("/"), rule("deny", IP, IP_ADDRESS, BLOCK)).action());
    }

    @Test void ipv6CanonicalMatch() {
        var context = new SecurityRequestContext("v6", "2001:db8:0:0:0:0:0:1", "GET", "/", Map.of(), new byte[0]);
        assertEquals(BLOCK, evaluate(context, rule("v6", IP, "2001:db8::1", BLOCK)).action());
    }

    @Test void ipExceptionIsPerRule() {
        assertEquals(PASS, evaluate(request("/"), ipWithException()).action());
        var other = new SecurityRequestContext("other", "192.0.2.11", "GET", "/", Map.of(), new byte[0]);
        assertEquals(BLOCK, evaluate(other, ipWithException()).action());
        var result = evaluate(request("/"), ipWithException(), rule("another", IP, IP_ADDRESS, BLOCK));
        assertEquals("another", result.hits().getFirst().ruleId());
    }

    @Test void ipExceptionStillChecksContent() {
        var result = evaluate(request("/?k=marker"), ipWithException(), query(QueryTarget.VALUE, "marker"));
        assertEquals(BLOCK, result.action());
        assertEquals(QUERY_PARAMETER, result.hits().getFirst().ruleType());
    }

    @Test void decodedPathPreservesPlusAndExcludesQuery() {
        var context = request("/a+b%20c?x=unused");
        assertEquals("/a+b c", context.path());
        assertEquals(BLOCK, evaluate(context, rule("path", URL, "^/a\\+b c$", BLOCK)).action());
        assertEquals(PASS, evaluate(context, rule("path", URL, "unused", BLOCK)).action());
    }

    @Test void userAgentAllValues() {
        assertEquals(ALERT, evaluate(request("/"), rule("ua", USER_AGENT, "marker", ALERT)).action());
    }

    @Test void queryNamesOnly() {
        var names = query(QueryTarget.NAME, "marker");
        assertEquals(BLOCK, evaluate(request("/?marker=v"), names).action());
        assertEquals(PASS, evaluate(request("/?key=marker"), names).action());
    }

    @Test void queryValuesOnly() {
        var values = query(QueryTarget.VALUE, "marker");
        assertEquals(PASS, evaluate(request("/?marker=v"), values).action());
        assertEquals(BLOCK, evaluate(request("/?k=marker"), values).action());
    }

    @Test void repeatedParameters() {
        var context = request("/?k=a%26b&k=marker&k=");
        assertEquals(List.of("a&b", "marker", ""), context.queryParameters().get("k"));
        assertEquals(BLOCK, evaluate(context, query(QueryTarget.VALUE, "marker")).action());
    }

    @Test void chineseParameters() {
        var context = request("/?%E5%90%8D=%E6%A0%87%E8%AE%B0");
        assertEquals(BLOCK, evaluate(context, query(QueryTarget.NAME, "名")).action());
        assertEquals(BLOCK, evaluate(context, query(QueryTarget.VALUE, "标记")).action());
    }

    @ParameterizedTest
    @ValueSource(strings = {"application/json", "application/x-www-form-urlencoded", "text/plain"})
    void bodyTypes(String type) {
        String raw = switch (type) {
            case "application/json" -> "{\"k\":\"标记\"}";
            case "text/plain" -> "标记";
            default -> "key=%E6%A0%87%E8%AE%B0";
        };
        byte[] bytes = raw.getBytes(UTF_8);
        var context = new SecurityRequestContext("body", IP_ADDRESS, "POST", "/",
                Map.of("Content-Type", List.of(type + "; charset=UTF-8")), bytes);
        assertEquals(BLOCK, evaluate(context, rule("body", REQUEST_BODY, "标记", BLOCK)).action());
        assertArrayEquals(bytes, context.body());
    }

    @Test void explicitCharset() {
        var context = new SecurityRequestContext("id", IP_ADDRESS, "POST", "/",
                Map.of("Content-Type", List.of("Text/Plain; Charset=\"GBK\"")), "标记".getBytes(Charset.forName("GBK")));
        assertEquals(BLOCK, evaluate(context, rule("body", REQUEST_BODY, "标记", BLOCK)).action());
    }

    @Test void defensiveCopies() {
        var values = new ArrayList<>(List.of("original"));
        var headers = new HashMap<>(Map.of("Content-Type", List.of("text/plain"), "X-Tag", values));
        byte[] body = {65};
        var context = new SecurityRequestContext("id", IP_ADDRESS, "POST", "/?a=1", headers, body);
        values.clear();
        headers.clear();
        body[0] = 0;
        context.body()[0] = 1;
        assertEquals("original", context.headers().get("x-tag").getFirst());
        assertThrows(UnsupportedOperationException.class, () -> context.headers().get("x-tag").clear());
        assertThrows(UnsupportedOperationException.class, () -> context.queryParameters().get("a").clear());
        assertThrows(UnsupportedOperationException.class, () -> context.queryParameters().clear());
        assertArrayEquals(new byte[]{65}, context.body());
        assertEquals("A", context.bodyText().orElseThrow());
    }

    @Test void disabled() {
        var disabled = new SecurityRule("off", "off", URL, false, 1, "marker", BLOCK, RiskLevel.LOW, "");
        assertEquals(PASS, evaluate(request("/marker"), disabled).action());
    }

    @Test void alertThenBlockStopsLaterFilters() {
        var result = evaluate(request("/marker?q=marker"), rule("late", QUERY_PARAMETER, "marker", ALERT),
                rule("ua", USER_AGENT, "marker", BLOCK), rule("path", URL, "marker", ALERT));
        assertEquals(BLOCK, result.action());
        assertEquals(List.of("path", "ua"), result.hits().stream().map(DetectionResult.Hit::ruleId).toList());
    }

    @Test void alertsAccumulateInPriorityOrder() {
        var result = evaluate(request("/marker"), rule("z", URL, "marker", ALERT),
                new SecurityRule("first", "first", URL, true, 0, "marker", ALERT, RiskLevel.CRITICAL, ""),
                rule("ua", USER_AGENT, "agent", ALERT));
        assertEquals(ALERT, result.action());
        assertEquals(List.of("first", "z", "ua"), result.hits().stream().map(DetectionResult.Hit::ruleId).toList());
        assertEquals(RiskLevel.CRITICAL, result.hits().getFirst().riskLevel());
        assertThrows(UnsupportedOperationException.class, () -> result.hits().clear());
    }

    @Test void explicitOrderAndImmutableFilterList() {
        var repo = new RuleRepository(1, List.of(rule("url", URL, "marker", BLOCK), rule("ua", USER_AGENT, "agent", ALERT)));
        var filters = new ArrayList<SecurityFilter>(List.of(new UserAgentFilter(), new UrlFilter()));
        var chain = new SecurityFilterChain(repo, filters);
        filters.clear();
        var result = chain.evaluate(request("/marker"));
        assertEquals(1, result.hits().size());
        assertEquals("url", result.hits().getFirst().ruleId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "[", "(marker)+", "a|b", "m*", "\\1", "^$"})
    void rejectsInvalidOrComplexExpressions(String expression) {
        assertThrows(IllegalArgumentException.class,
                () -> new RuleRepository(1, List.of(rule("id", URL, expression, BLOCK))));
    }

    @Test void duplicateId() {
        assertThrows(IllegalArgumentException.class, () -> new RuleRepository(1, List.of(
                rule("same", URL, "a", ALERT), rule("same", USER_AGENT, "b", BLOCK))));
    }

    @Test void inputLimitsAndMissingFields() {
        assertThrows(IllegalArgumentException.class, () -> new RuleRepository(1,
                IntStream.rangeClosed(0, RuleCompiler.MAX_RULES).mapToObj(i -> rule("id" + i, URL, "x", ALERT)).toList()));
        assertThrows(IllegalArgumentException.class, () -> new RuleRepository(1,
                List.of(rule("id", URL, "x".repeat(RuleCompiler.MAX_PATTERN + 1), ALERT))));
        assertThrows(IllegalArgumentException.class, () -> new RuleRepository(1, List.of(rule("id", URL, "x", null))));
        assertThrows(IllegalArgumentException.class, () -> request("/" + "x".repeat(16384)));
        assertThrows(IllegalArgumentException.class, () -> new SecurityRequestContext("id", IP_ADDRESS,
                "POST", "/", Map.of(), new byte[SecurityRequestContext.MAX_BODY_BYTES + 1]));
    }

    @Test void failedUpdatePreservesOriginalSnapshot() {
        var source = new ArrayList<>(List.of(rule("first", URL, "marker", BLOCK)));
        var repo = new RuleRepository(1, source);
        source.clear();
        var first = repo.current();
        assertThrows(IllegalArgumentException.class, () -> repo.replace(2, List.of(rule("bad", URL, "[", BLOCK))));
        assertSame(first, repo.current());
        assertThrows(UnsupportedOperationException.class, () -> first.rules(URL).clear());
        assertEquals(BLOCK, SecurityFilterChain.standard(repo).evaluate(request("/marker")).action());
    }

    @Test void replacementDuringDetectionUsesOneVersion() throws Exception {
        var repo = new RuleRepository(1, List.of(rule("first", URL, "marker", BLOCK)));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        SecurityFilter pause = new SecurityFilter() {
            public String name() { return "gate"; }
            public int order() { return 1; }
            public DetectionResult detect(SecurityRequestContext context, RuleSnapshot snapshot) {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return new DetectionResult(List.of());
            }
        };
        var chain = new SecurityFilterChain(repo, List.of(pause, new UrlFilter()));
        var pending = CompletableFuture.supplyAsync(() -> chain.evaluate(request("/marker")));
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            repo.replace(2, List.of());
        } finally {
            release.countDown();
        }
        var old = pending.get(5, TimeUnit.SECONDS);
        assertEquals(1, old.policyVersion());
        assertEquals(BLOCK, old.action());
        var next = chain.evaluate(request("/marker"));
        assertEquals(2, next.policyVersion());
        assertEquals(PASS, next.action());
    }

    @Test void concurrentDecisionsRemainIndependent() {
        var chain = SecurityFilterChain.standard(new RuleRepository(1, List.of(query(QueryTarget.VALUE, "marker"))));
        try (var workers = Executors.newFixedThreadPool(8)) {
            var jobs = IntStream.range(0, 100).mapToObj(i -> CompletableFuture.runAsync(() -> {
                boolean hit = i % 2 == 0;
                var context = request("/" + i + "?key=" + (hit ? "marker" : "normal"));
                assertEquals(hit ? BLOCK : PASS, chain.evaluate(context).action());
            }, workers)).toArray(CompletableFuture[]::new);
            CompletableFuture.allOf(jobs).join();
        }
    }
}
