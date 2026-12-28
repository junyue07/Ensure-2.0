package com.ensure.engine.ratelimit;

import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.stream.IntStream;

import static com.ensure.engine.ratelimit.RateLimitPolicy.Scope.*;
import static com.ensure.engine.ratelimit.RateLimitResult.Outcome.*;
import static com.ensure.engine.ratelimit.TrafficControl.BanOutcome.*;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class TrafficControlTest {
    private final AtomicLong now = new AtomicLong();
    private static final String IP1 = "192.0.2.1";
    private static final String IP2 = "192.0.2.2";
    private static final BanPolicy BAN = new BanPolicy(true, 60, 3600, 86400, 10);

    private TrafficControl control(int max, BanPolicy ban) {
        return new TrafficControl(new RateLimitPolicy(true, 30, max, IP, 10, Map.of()), ban, now::get);
    }

    private void advance(int seconds) {
        now.addAndGet(SECONDS.toNanos(seconds));
    }

    private List<TrafficControl.Result> concurrent(TrafficControl gate) {
        try (var pool = Executors.newFixedThreadPool(16)) {
            var tasks = IntStream.range(0, 500).mapToObj(i ->
                    CompletableFuture.supplyAsync(() -> gate.check(IP1, "/same"), pool)).toList();
            return tasks.stream().map(CompletableFuture::join).toList();
        }
    }

    @Test void thresholdAtSameInstant() {
        var gate = control(100, BanPolicy.OFF);
        for (int i = 1; i <= 100; i++) {
            var result = gate.check(IP1, "/").rate();
            assertEquals(ALLOWED, result.outcome());
            assertEquals(100 - i, result.remaining());
        }
        var denied = gate.check(IP1, "/").rate();
        assertEquals(LIMITED, denied.outcome());
        assertEquals(30, denied.retryAfterSeconds());
    }

    @Test void openLeftBoundaryAndIndependentAging() {
        var gate = control(2, BanPolicy.OFF);
        gate.check(IP1, "/");
        advance(10);
        gate.check(IP1, "/");
        advance(20);
        now.decrementAndGet();
        var wait = gate.check(IP1, "/").rate();
        assertEquals(1, wait.retryAfterNanos());
        assertEquals(1, wait.retryAfterSeconds());
        now.incrementAndGet();
        assertEquals(ALLOWED, gate.check(IP1, "/").rate().outcome());
        assertEquals(10, gate.check(IP1, "/").retryAfterSeconds());
    }

    @Test void rejectedRequestsDoNotExtendWindowOrOccupyExtraSlots() {
        var gate = control(1, BanPolicy.OFF);
        gate.check(IP1, "/");
        advance(29);
        for (int i = 0; i < 10000; i++) assertEquals(LIMITED, gate.check(IP1, "/").rate().outcome());
        assertEquals(1, gate.windowKeys());
        advance(1);
        assertEquals(ALLOWED, gate.check(IP1, "/").rate().outcome());
    }

    @Test void monotonicClockWraparound() {
        now.set(Long.MAX_VALUE - 10);
        var gate = control(1, BanPolicy.OFF);
        gate.check(IP1, "/");
        advance(1);
        assertEquals(29, gate.check(IP1, "/").retryAfterSeconds());
        advance(29);
        assertEquals(ALLOWED, gate.check(IP1, "/").rate().outcome());
    }

    @Test void ipsAreIndependent() {
        var gate = control(1, BanPolicy.OFF);
        gate.check(IP1, "/a");
        assertEquals(LIMITED, gate.check(IP1, "/b").rate().outcome());
        assertEquals(ALLOWED, gate.check(IP2, "/a").rate().outcome());
    }

    @Test void routeKeysComeOnlyFromConfiguration() {
        var routes = new HashMap<>(Map.of("/a", "a", "/b", "b", "/also-a", "a"));
        var rate = new RateLimitPolicy(true, 10, 1, IP_ROUTE, 8, routes);
        routes.clear();
        var gate = new TrafficControl(rate, BanPolicy.OFF, now::get);
        assertEquals("a", gate.check(IP1, "/a").routeId());
        assertEquals(ALLOWED, gate.check(IP1, "/b").rate().outcome());
        assertEquals(LIMITED, gate.check(IP1, "/also-a").rate().outcome());
        for (int i = 0; i < 1000; i++) assertEquals("other", gate.check(IP1, "/" + i).routeId());
        assertEquals(3, gate.windowKeys());
    }

    @Test void exactConcurrentQuota() {
        var gate = control(100, BanPolicy.OFF);
        var results = concurrent(gate);
        assertEquals(100, results.stream().filter(r -> r.rate().outcome() == ALLOWED).count());
        assertEquals(400, results.stream().filter(r -> r.rate().outcome() == LIMITED).count());
    }

    @Test void capacityIsStrictAndReclaimed() {
        var gate = new TrafficControl(new RateLimitPolicy(true, 30, 1, IP, 1, Map.of()), BAN, now::get);
        gate.check(IP1, "/");
        var result = gate.check(IP2, "/");
        assertEquals(RateLimitResult.Outcome.CAPACITY, result.rate().outcome());
        assertEquals(1, result.retryAfterSeconds());
        assertFalse(gate.isBanned(IP2));
        advance(30);
        gate.cleanup(() -> fail());
        assertEquals(0, gate.windowKeys());
        assertEquals(ALLOWED, gate.check(IP2, "/").rate().outcome());
    }

    @Test void concurrentUniqueKeysCannotOverbook() {
        var gate = control(1, BanPolicy.OFF);
        long accepted = IntStream.range(1, 200).parallel().filter(i ->
                gate.check("192.0.2." + i, "/").rate().outcome() == ALLOWED).count();
        assertEquals(10, accepted);
        assertEquals(10, gate.windowKeys());
    }

    @Test void oneConcurrentBanAndNoExtension() {
        var gate = control(1, BAN);
        var results = concurrent(gate);
        assertEquals(1, results.stream().filter(r -> r.ban().outcome() == CREATED).count());
        assertEquals(498, results.stream().filter(r -> r.ban().outcome() == ACTIVE).count());
        assertEquals(1, gate.activeBans());
        advance(59);
        assertEquals(NOT_CHECKED, gate.check(IP1, "/").rate().outcome());
        advance(1);
        assertFalse(gate.isBanned(IP1));
        var result = gate.check(IP1, "/");
        assertTrue(result.expired());
        assertEquals(ALLOWED, result.rate().outcome());
        assertEquals(2, gate.check(IP1, "/").ban().violations());
    }

    @Test void repeatedBansAndCap() {
        var gate = control(1, new BanPolicy(true, 60, 150, 86400, 4));
        for (int duration : List.of(60, 120, 150, 150)) {
            assertEquals(ALLOWED, gate.check(IP1, "/").rate().outcome());
            var denied = gate.check(IP1, "/");
            assertEquals(duration, denied.ban().durationSeconds());
            assertEquals(duration, denied.retryAfterSeconds());
            assertTrue(gate.isBanned(IP1));
            advance(duration);
        }
        assertEquals(3600, BAN.durationSeconds(Integer.MAX_VALUE));
    }

    @Test void manualReleasePreservesQuotaAndHistory() {
        var gate = control(1, BAN);
        gate.check(IP1, "/");
        gate.check(IP1, "/");
        assertTrue(gate.unban(IP1));
        assertFalse(gate.unban(IP1));
        assertFalse(gate.isBanned(IP1));
        advance(30);
        assertEquals(ALLOWED, gate.check(IP1, "/").rate().outcome());
        assertEquals(120, gate.check(IP1, "/").ban().durationSeconds());
    }

    @Test void historyCapacityAndExpiration() {
        var gate = control(1, new BanPolicy(true, 60, 120, 90, 1));
        gate.check(IP1, "/");
        gate.check(IP1, "/");
        gate.check(IP2, "/");
        assertEquals(TrafficControl.BanOutcome.CAPACITY, gate.check(IP2, "/").ban().outcome());
        assertEquals(1, gate.historySize());
        var released = new AtomicInteger();
        advance(60);
        gate.cleanup(released::incrementAndGet);
        gate.cleanup(released::incrementAndGet);
        assertEquals(1, released.get());
        assertEquals(1, gate.historySize());
        advance(30);
        gate.cleanup(released::incrementAndGet);
        assertEquals(0, gate.historySize());
        gate.check(IP1, "/");
        assertEquals(1, gate.check(IP1, "/").ban().violations());
    }

    @Test void shortHistoryDoesNotCancelLiveBan() {
        var gate = control(1, new BanPolicy(true, 60, 120, 5, 1));
        gate.check(IP1, "/");
        gate.check(IP1, "/");
        advance(10);
        gate.cleanup(() -> fail());
        assertTrue(gate.isBanned(IP1));
        assertEquals(1, gate.historySize());
    }

    @Test void disabledPoliciesAllocateNoState() {
        var gate = new TrafficControl(RateLimitPolicy.OFF, BanPolicy.OFF, now::get);
        for (int i = 0; i < 200; i++) assertEquals(ALLOWED, gate.check(IP1, "/").rate().outcome());
        assertEquals(0, gate.windowKeys());
        assertEquals(0, gate.historySize());
    }

    @Test void invalidCapacityAndDurationRejected() {
        assertThrows(IllegalArgumentException.class, () -> new RateLimitPolicy(true, 1, 10000, IP, 100000, Map.of()));
        assertThrows(IllegalArgumentException.class, () -> new BanPolicy(true, 60, 59, 10, 2));
        assertThrows(IllegalArgumentException.class, () -> new BanPolicy(true, 1, 2, 10, 0));
    }
}
