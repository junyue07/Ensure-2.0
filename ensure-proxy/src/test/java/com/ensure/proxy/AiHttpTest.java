package com.ensure.proxy;

import com.ensure.contracts.*;
import com.ensure.engine.masking.SensitiveDetector.*;
import com.ensure.proxy.config.AiConfig;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.net.Socket;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static com.ensure.proxy.AiDemo.*;
import static org.junit.jupiter.api.Assertions.*;

class AiHttpTest extends AiHttpSupport {
    static AiConfig config(int timeout) {
        return new AiConfig(true,"unused",1,1,8,timeout,1,1,8,1024);
    }

    static Result person(TextCandidate item) {
        return new Result(Status.COMPLETE,List.of(new SensitiveEntity(item.itemId()+":ner:0",
                item.itemId(),SensitiveType.PERSON,5,7,DetectionSource.NER)));
    }

    @Test void disabledCannotSilentlyAcceptModelFields() throws Exception {
        assertThrows(IOException.class, () -> start(AiConfig.OFF,null));
        policy.remove("sources");
        Files.writeString(mask, policy.toString());
        start(AiConfig.OFF,null);
        assertNull(app.aiStats());
        assertEquals("林禾参与尚未公开的星河计划，联系邮箱为s***@example.com。",get("mixed").get("content").asText());
        assertEquals(HIDDEN,get("person").get("description").asText());
    }

    @Test void enabledMissingModelsStopsBeforeListening() {
        assertThrows(IOException.class, () -> start(config(500),null));
        assertNull(app);
    }

    @Test void failuresHideAndDoNotBreakWafOrRateLimit() throws Exception {
        var document = (ObjectNode) JSON.readTree(rules.toFile());
        ((ObjectNode)document.get("rateLimit")).put("enabled",true).put("maxRequests",6);
        Files.writeString(rules,document.toString());
        var calls = new AtomicInteger();
        start(config(800), items -> switch (calls.incrementAndGet()) {
            case 1 -> throw new IllegalStateException("synthetic-inference-error");
            case 2 -> List.of();
            case 3 -> List.of(new Result(Status.COMPLETE,List.of(new SensitiveEntity("x","wrong",
                    SensitiveType.PERSON,0,1, DetectionSource.NER))));
            default -> List.of(person(items.getFirst()));
        });
        for (int i = 0; i < 3; i++) assertEquals(HIDDEN,get("person").get("description").asText());
        assertEquals("项目联络员林*已提交材料。",get("person").get("description").asText());
        send("/__ensure_demo_block__",403);
        send("/demo/public",200);
        assertTrue(send("/demo/public",429).headers().firstValue("Retry-After").isPresent());
        assertEquals(3,app.aiStats().fallbacks());
        assertEquals(2,app.aiStats().outcomes().get(Status.BATCH_MISMATCH));
        assertEquals(1,app.stats().ruleBlocks());
        assertEquals(1,app.stats().rateLimited());
    }

    @Test void activeAndQueuedTimeoutDoNotReleaseNativeSlotOrDelayOrdinaryTraffic() throws Exception {
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var thread = new AtomicReference<String>();
        start(config(1200),items -> {
            calls.incrementAndGet();
            thread.set(Thread.currentThread().getName());
            started.countDown();
            try {
                if (!release.await(6,SECONDS)) throw new IllegalStateException();
            } catch (InterruptedException e) { throw new IllegalStateException(e); }
            return List.of(person(items.getFirst()));
        });
        try {
            var first = client.sendAsync(request("/demo/person"),HttpResponse.BodyHandlers.ofString());
            assertTrue(started.await(3,SECONDS));
            var queued = client.sendAsync(request("/demo/person"),HttpResponse.BodyHandlers.ofString());
            await(() -> app.aiStats().queued() == 1);
            assertEquals(HIDDEN,get("person").get("description").asText());
            assertEquals(1,app.aiStats().rejected());
            long start = System.nanoTime();
            send("/demo/public",200);
            System.out.printf("isolated plain HTTP %.2f ms%n",(System.nanoTime()-start)/1e6);
            assertFalse(first.isDone());
            for (var future : List.of(first, queued)) {
                var response = future.get(3,SECONDS);
                assertEquals(200,response.statusCode());
                assertEquals(HIDDEN,JSON.readTree(response.body()).at("/data/description").asText());
            }
            await(() -> app.aiStats().timeouts() == 2);
            assertEquals(1,app.aiStats().active());
            assertEquals(0,app.aiStats().queued());
            assertEquals(1,calls.get());
            assertTrue(thread.get().startsWith("ensure-ai-worker-"));
        } finally { release.countDown(); }
        await(() -> app.aiStats().active() == 0);
        assertEquals(0,app.aiStats().successes());
        assertEquals(3,app.aiStats().fallbacks());
        assertEquals(1,app.aiStats().overruns());
        assertTrue(app.aiStats().overrunNanos() > 0);
        assertEquals("项目联络员林*已提交材料。",get("person").get("description").asText());
    }

    @Test void disconnectRemovesQueuedJob() throws Exception {
        var release = new CountDownLatch(1);
        start(config(1700),items -> {
            try { release.await(4,SECONDS); }
            catch (InterruptedException e) { throw new IllegalStateException(e); }
            return List.of(person(items.getFirst()));
        });
        var first = client.sendAsync(request("/demo/person"),HttpResponse.BodyHandlers.ofString());
        try {
            await(() -> app.aiStats().active() == 1);
            try (var socket = new Socket(HOST,app.port())) {
                socket.getOutputStream().write("GET /demo/person HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(UTF_8));
                await(() -> app.aiStats().queued() == 1);
                assertEquals(0,socket.getInputStream().available());
            }
            await(() -> app.aiStats().cancelled() == 1 && app.aiStats().queued() == 0);
        } finally { release.countDown(); }
        assertEquals(200,first.get(3,SECONDS).statusCode());
        assertEquals(1,app.aiStats().batches());
    }
}
