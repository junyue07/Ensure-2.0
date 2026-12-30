package com.ensure.inference;

import ai.onnxruntime.OrtException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.ensure.inference.InferenceResult.Status;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import static org.junit.jupiter.api.Assertions.*;

class LifecycleIT {
    private static final Path ROOT = Path.of("../models");
    private static final String NONE = "今日会议议程调整，周五再讨论。";
    private static final String ONE = "🧭星河计划已于上周向社会公开。";
    private static final String TWO = "星河计划去年已公开，星河计划今年再次展出。";

    @Test void launcherPreservesSupplementaryCharacters(@TempDir Path temp) throws Exception {
        var stdout = temp.resolve("output.json");
        var launcher = ProcessHandle.current().info().command().orElseThrow();
        var process = new ProcessBuilder(launcher, "-cp", System.getProperty("surefire.test.class.path"),
                Demo.class.getName(), "--models", ROOT.toString(), "--text", ONE, NONE)
                .redirectOutput(stdout.toFile()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        try {
            assertTrue(process.waitFor(90, TimeUnit.SECONDS));
            assertEquals(0, process.exitValue());
            var rows = new ObjectMapper().readTree(stdout.toFile());
            var e = rows.get(0).get("entities").get(0);
            assertEquals(1, e.get("start").intValue());
            assertEquals(5, e.get("end").intValue());
            assertEquals("星河计划", e.get("surface").asText());
            assertTrue(rows.get(1).get("entities").isEmpty());
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    @Test void invalidGraphFailsToOpen(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("model.onnx"), "invalid");
        assertThrows(OrtException.class, () -> LocalModel.open(
                new Deployment(dir, List.of(), true), new InferenceConfig(dir)));
    }

    @Test void deadlineAfterNerSkipsSecondGraphAndKeepsSessionReusable() throws Exception {
        try (var engine = new Inference(new InferenceConfig(ROOT))) {
            var checks = new java.util.concurrent.atomic.AtomicInteger();
            assertThrows(CancellationException.class, () ->
                    engine.inferBatch(List.of(ONE), () -> checks.incrementAndGet() == 2));
            assertEquals(1L, engine.timings().get("nerCalls"));
            assertFalse(engine.timings().containsKey("contextCalls"));
            assertEquals(Status.OK, engine.infer(ONE).status());
            assertEquals(1L, engine.timings().get("contextCalls"));
        }
    }

    @Test void mixedBatchAndConcurrentClose() throws Exception {
        var engine = new Inference(new InferenceConfig(ROOT));
        try (engine; var pool = Executors.newFixedThreadPool(4)) {
            var empty = new InferenceResult(Status.OK,List.of());
            var rows = engine.inferBatch(Arrays.asList(TWO, NONE, null, ONE, "甲".repeat(127), "[E1]"));
            assertEquals(List.of(Status.OK,Status.OK,Status.INVALID_INPUT,Status.OK,Status.TOO_LONG,Status.INVALID_INPUT),
                    rows.stream().map(InferenceResult::status).toList());
            assertEquals(empty, rows.get(1));
            assertEquals(List.of(0,10), rows.get(0).entities().stream().map(InferenceResult.Entity::start).toList());
            assertEquals(1, rows.get(3).entities().getFirst().start());
            var inputs = List.of(ONE, NONE, TWO);
            var expected = inputs.stream().map(engine::infer).toList();
            assertEquals(2, expected.get(2).entities().size());
            var futures = new ArrayList<Future<InferenceResult>>();
            for (int i = 0; i < 24; i++) {
                String text = inputs.get(i % inputs.size());
                futures.add(pool.submit(() -> engine.infer(text)));
            }
            for (int i = 0; i < futures.size(); i++) {
                assertEquals(expected.get(i % inputs.size()), futures.get(i).get(30, TimeUnit.SECONDS));
            }

            // 在调用已进入读锁、尚未送入模型时发起关闭，确认在途结果完整返回。
            var reading = new CountDownLatch(1);
            var closing = new CountDownLatch(1);
            var inFlight = pool.submit(() -> engine.inferBatch(new AbstractList<String>() {
                public int size() { return 1; }
                public String get(int index) {
                    reading.countDown();
                    try {
                        assertTrue(closing.await(5, TimeUnit.SECONDS));
                    } catch (InterruptedException e) {
                        throw new AssertionError(e);
                    }
                    return ONE;
                }
            }));
            assertTrue(reading.await(5, TimeUnit.SECONDS));
            var closed = pool.submit(() -> {
                closing.countDown();
                engine.close();
                return true;
            });
            assertEquals(List.of(expected.getFirst()), inFlight.get(30, TimeUnit.SECONDS));
            assertTrue(closed.get(30, TimeUnit.SECONDS));
            assertEquals(Status.UNAVAILABLE, engine.infer(NONE).status());
            assertNotEquals(empty, engine.infer(NONE));
        }
        engine.close();
    }

    @Test void boundedWorkAndNoPartialResults() throws Exception {
        try (var engine = new Inference(new InferenceConfig(ROOT, 6,1,2,1,64))) {
            assertEquals(Status.LIMIT_EXCEEDED, engine.inferBatch(List.of(NONE,NONE,NONE)).getFirst().status());
            assertEquals(Status.LIMIT_EXCEEDED, engine.infer("甲".repeat(63)).status());
            assertEquals(Status.LIMIT_EXCEEDED, engine.infer(TWO).status());
            var failed = engine.inferBatch(List.of(ONE,ONE));
            assertTrue(failed.stream().allMatch(r -> r.status() == Status.LIMIT_EXCEEDED && r.entities().isEmpty()));
            assertEquals(Status.OK, engine.infer(NONE).status());
        }
    }
}
