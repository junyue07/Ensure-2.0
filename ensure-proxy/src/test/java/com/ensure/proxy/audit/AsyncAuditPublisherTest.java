package com.ensure.proxy.audit;

import com.ensure.contracts.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class AsyncAuditPublisherTest {
    private SecurityEvent sample() {
        return new SecurityEvent(UUID.randomUUID(), "sample", "demo", RuleType.URL,
                RiskLevel.LOW, SecurityAction.ALERT, Instant.now(), 2, SecurityEvent.Type.RULE_ALERT,
                1, 0, "test");
    }

    @Test void consumerSurvivesFailureAndDrainsOnClose() {
        var attempts = new AtomicInteger();
        var thread = new AtomicReference<Thread>();
        var audit = new AsyncAuditPublisher(10, event -> {
            thread.set(Thread.currentThread());
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("synthetic failure");
        });
        try (audit) {
            for (int i = 0; i < 10; i++) audit.publish(sample());
        }
        assertEquals(10, attempts.get());
        assertNotSame(Thread.currentThread(), thread.get());
        assertFalse(thread.get().isAlive());
        assertEquals(new AsyncAuditPublisher.Stats(0, 9, 1, 0), audit.stats());
        audit.publish(sample());
        assertEquals(1, audit.stats().dropped());
    }

    @Test void stuckConsumerGetsInterruptedAfterDeadline() throws Exception {
        var entered = new CountDownLatch(1);
        var thread = new AtomicReference<Thread>();
        var audit = new AsyncAuditPublisher(1, event -> {
            thread.set(Thread.currentThread());
            entered.countDown();
            try {
                new CountDownLatch(1).await();
            } catch (InterruptedException stopped) {
                throw new IllegalStateException("interrupted");
            }
        });
        try (audit) {
            audit.publish(sample());
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            audit.publish(sample());
        }
        assertFalse(thread.get().isAlive());
        assertEquals(new AsyncAuditPublisher.Stats(0, 0, 1, 1), audit.stats());
    }

    @Test void concurrentOffersHaveExactAccounting() {
        var audit = new AsyncAuditPublisher(8, event -> {});
        try (audit; var pool = Executors.newFixedThreadPool(8)) {
            for (int i = 0; i < 1000; i++) pool.execute(() -> audit.publish(sample()));
        }
        var stats = audit.stats();
        assertEquals(1000, stats.succeeded() + stats.dropped());
        assertEquals(0, stats.failed());
        assertEquals(0, stats.queued());
    }
}
