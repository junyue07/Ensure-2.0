package com.ensure.proxy.audit;

import com.ensure.contracts.*;
import com.ensure.proxy.config.AuditRow;
import java.nio.file.*;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(8)
class AsyncAuditPublisherTest {
    @Test void terminalPressureAndDiskFailuresAreObservable(@TempDir Path dir) throws Exception {
        UUID instance=UUID.randomUUID();
        var row=new AuditRow(UUID.randomUUID(),"demo",instance,1,2,1,"GET",null,403,true,
                "BLOCK","BLOCK",3,List.of(),0,"NOT_ATTEMPTED",0,"REMOTE",null,-1,null,0,
                0,0,0,false,null,Set.of(),Set.of(),Set.of(),0,List.of());
        var segment=new TraceSegments(dir,instance);
        var entered=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        try(var audit=new AsyncAuditPublisher(1,event->{
            entered.countDown();
            try { release.await(3,TimeUnit.SECONDS); }
            catch(InterruptedException e){Thread.currentThread().interrupt();}
        },segment)){
            audit.publish(sample());
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            audit.terminal(row);
            audit.terminal(row);
            release.countDown();
        }
        assertEquals(1,segment.health().dropped());
        assertEquals(1,segment.health().seq());
        var broken=new TraceSegments(Files.createFile(dir.resolve("unwritable")),instance);
        broken.append(row);
        broken.flush(true);
        assertEquals(1,broken.health().failed());
    }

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
