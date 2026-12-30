package com.ensure.proxy.ai;

import com.ensure.contracts.*;
import com.ensure.engine.masking.SensitiveDetector.*;
import com.ensure.inference.InferenceResult;
import com.ensure.proxy.config.AiConfig;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;
import static java.util.concurrent.TimeUnit.*;

class AiDispatcherTest {
    private static final TextCandidate ITEM = new TextCandidate("x","/s","s","🧭星河");
    private static final AiConfig SMALL = new AiConfig(true,"unused",1,1,2,1000,1,1,8,1024);

    @Test void closeDrainsQueueButKeepsRunningSessionAlive() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var service = new AiDispatcher(SMALL, new AiDispatcher.Backend() {
            @Override public List<Result> infer(List<TextCandidate> items) {
                started.countDown();
                try { release.await(4, SECONDS); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
                return List.of(new Result(Status.COMPLETE,List.of()));
            }
            @Override public void close() { closes.incrementAndGet(); }
        });
        try (service) {
            var first = service.submit(List.of(ITEM));
            assertTrue(started.await(2,SECONDS));
            var queued = service.submit(List.of(ITEM));
            service.stopAccepting();
            assertEquals(Status.CLOSING,queued.get(1,SECONDS).get("x").status());
            assertEquals(Status.CLOSING,service.submit(List.of(ITEM)).get(1,SECONDS).get("x").status());
            assertEquals(0,closes.get());
            release.countDown();
            assertEquals(Status.COMPLETE,first.get(2,SECONDS).get("x").status());
        } finally { release.countDown(); }
        service.close();
        assertEquals(1,closes.get());
        assertTrue(service.stats().released());
        assertEquals(1,service.stats().emptyTexts());
        assertEquals(0,service.stats().queued());
    }

    @Test void invalidModelSurfaceAndOffsetsAreNotEmptySuccess() {
        for (int[] span : new int[][]{{0,1},{-1,2},{1,4},{1,1}}) {
            var entity = new InferenceResult.Entity(SensitiveType.PERSON,span[0],span[1],"星河",null,null);
            var result = new InferenceResult(InferenceResult.Status.OK,List.of(entity));
            assertEquals(Status.INVALID_ENTITY,OnnxBackend.convert(ITEM,result).status());
        }
        for (var status : InferenceResult.Status.values()) {
            if (status == InferenceResult.Status.OK) continue;
            assertEquals(status.name(),OnnxBackend.convert(ITEM,
                    new InferenceResult(status,List.of())).status().name());
        }
    }

    @Test void retainsAllUncalibratedScoresAndCodePointSpans() {
        var scores = new EnumMap<InferenceResult.Disclosure,Double>(InferenceResult.Disclosure.class);
        for (var state : InferenceResult.Disclosure.values()) scores.put(state,0.25);
        var e = new InferenceResult.Entity(SensitiveType.PROJECT,1,3,"星河",InferenceResult.Disclosure.DISCLOSED,scores);
        var converted = OnnxBackend.convert(ITEM,new InferenceResult(InferenceResult.Status.OK,List.of(e)));
        var project = converted.entities().getFirst();
        assertEquals(1,project.start());
        assertEquals(3,project.end());
        assertEquals(4,project.project().scores().size());
        assertEquals(ProjectContext.State.DISCLOSED,project.project().state());
        assertFalse(project.toString().contains("星河"));
    }
}
