package com.ensure.proxy.ai;

import com.ensure.contracts.*;
import com.ensure.engine.masking.ModelDetector;
import com.ensure.engine.masking.SensitiveDetector.Result;
import com.ensure.engine.masking.SensitiveDetector.Status;
import com.ensure.proxy.config.AiConfig;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;
import static java.util.concurrent.TimeUnit.*;
import static com.ensure.engine.masking.SensitiveDetector.Status.*;

/** 一个响应对应一个有界任务。取消等待不打断 JNI，也不提前归还正在使用的工作线程。 */
public final class AiDispatcher implements ModelDetector, AutoCloseable {
    @FunctionalInterface
    public interface Backend extends AutoCloseable {
        List<Result> infer(List<TextCandidate> items);
        default List<Result> infer(List<TextCandidate> items, BooleanSupplier expired) { return infer(items); }
        default Map<String, Long> timings() { return Map.of(); }
        @Override default void close() throws Exception {}
    }

    public record Stats(long requests, long texts, long batches, long successes, long emptyTexts,
                        long rejected, long timeouts, long errors, long exceeded, long cancelled, long fallbacks,
                        int queued, int active, int peakQueued, long queueNanos, long inferenceNanos,
                        Map<SensitiveType, Long> entities, Map<ProjectContext.State, Long> disclosures,
                        Map<Status, Long> outcomes, boolean closeTimeout, boolean released,
                        long overruns, long overrunNanos, Map<String, Long> phases) {}

    private final AiConfig config;
    private final Backend backend;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor timer = new ScheduledThreadPoolExecutor(1,
            Thread.ofPlatform().name("ensure-ai-timeout").daemon(true).factory());
    private final LongAdder requests = new LongAdder(), texts = new LongAdder(), batches = new LongAdder(),
            empty = new LongAdder(), cancelled = new LongAdder(), fallbacks = new LongAdder(),
            queueTime = new LongAdder(), inferenceTime = new LongAdder(),
            overruns = new LongAdder(), overrunTime = new LongAdder();
    private final AtomicInteger peak = new AtomicInteger();
    private final Map<SensitiveType, Long> entities = new ConcurrentHashMap<>();
    private final Map<ProjectContext.State, Long> disclosures = new ConcurrentHashMap<>();
    private final Map<Status, Long> outcomes = new ConcurrentHashMap<>();
    private volatile boolean stopping, closeTimeout, released;

    public AiDispatcher(AiConfig config, Backend backend) {
        this(config,backend,"single");
    }

    private final String siteId;

    public AiDispatcher(AiConfig config, Backend backend, String siteId) {
        this.siteId=siteId;
        this.config = config;
        this.backend = Objects.requireNonNull(backend);
        timer.setRemoveOnCancelPolicy(true);
        workers = new ThreadPoolExecutor(config.workerThreads(), config.workerThreads(), 0, MILLISECONDS,
                new ArrayBlockingQueue<>(config.queueCapacity()),
                Thread.ofPlatform().name("ensure-ai-worker-", 1).factory(), new ThreadPoolExecutor.AbortPolicy()) {
            @Override protected void terminated() {
                // 即使关闭等待超时，最后一个工作线程真正退出后才关闭模型。
                timer.shutdown();
                try {
                    backend.close();
                    released = true;
                } catch (Exception | LinkageError failed) {
                    LoggerFactory.getLogger(AiDispatcher.class).error("推理资源关闭失败");
                }
            }
        };
    }

    @Override public synchronized CompletableFuture<Map<String, Result>> submit(List<TextCandidate> items) {
        requests.increment();
        texts.add(items.size());
        var job = new Job(items);
        if (stopping) job.fail(CLOSING);
        else if (items.isEmpty() || items.size() > config.maxBatchSize()) job.fail(LIMIT_EXCEEDED);
        else {
            try {
                workers.execute(job);
                peak.accumulateAndGet(workers.getQueue().size(), Math::max);
                // 仅已接收的任务持有计时器，完成即移除，数量受工作槽和队列容量约束。
                var alarm = timer.schedule(() -> job.fail(TIMEOUT), job.remaining(), NANOSECONDS);
                job.output.whenComplete((v, e) -> alarm.cancel(false));
            } catch (RejectedExecutionException full) {
                job.fail(QUEUE_FULL);
            }
        }
        return job.output;
    }

    private final class Job implements Runnable {
        final long start = System.nanoTime();
        final List<TextCandidate> items;
        final CompletableFuture<Map<String, Result>> output = new CompletableFuture<>();

        Job(List<TextCandidate> items) {
            this.items = List.copyOf(items);
            output.whenComplete((v, error) -> {
                if (output.isCancelled()) {
                    workers.remove(this);
                    cancelled.increment();
                }
            });
        }

        long remaining() { return MILLISECONDS.toNanos(config.timeoutMs()) - (System.nanoTime() - start); }

        void fail(Status status) {
            if (output.isDone()) return;
            workers.remove(this);
            var failed = new HashMap<String, Result>();
            for (var item : items) failed.put(item.itemId(), new Result(status, List.of()));
            if (output.complete(Map.copyOf(failed))) {
                outcomes.merge(status, 1L, Long::sum);
                fallbacks.increment();
            }
        }

        @Override public void run() {
            if (output.isDone()) return;
            if (stopping) { fail(CLOSING); return; }
            if (remaining() <= 0) { fail(TIMEOUT); return; }
            long before = System.nanoTime();
            queueTime.add(before - start);
            batches.increment();
            try {
                List<Result> rows;
                try {
                    rows = backend.infer(items, () -> output.isDone() || remaining() <= 0);
                } finally {
                    long end = System.nanoTime();
                    inferenceTime.add(end - before);
                    if (Boolean.getBoolean("ensure.timings"))
                        LoggerFactory.getLogger(AiDispatcher.class).info("siteId={} inferenceUs={}",siteId,(end-before)/1000);
                    // 只统计越过截止时间后，后端仍实际占用工作线程的时长。
                    long late = end - start - MILLISECONDS.toNanos(config.timeoutMs());
                    if (late > 0) {
                        overruns.increment();
                        overrunTime.add(Math.min(end - before, late));
                    }
                }
                if (output.isDone()) return;
                if (rows.size() != items.size()) { fail(BATCH_MISMATCH); return; }
                var mapped = new HashMap<String, Result>();
                for (int i = 0; i < rows.size(); i++) {
                    var row = rows.get(i);
                    if (!row.complete()) { fail(row.status()); return; }
                    var id = items.get(i).itemId();
                    if (mapped.put(id, row) != null || row.entities().stream().anyMatch(e -> !id.equals(e.itemId()))) {
                        fail(BATCH_MISMATCH);
                        return;
                    }
                }
                if (remaining() <= 0) { fail(TIMEOUT); return; }
                if (!output.complete(Map.copyOf(mapped))) return;
                outcomes.merge(COMPLETE, 1L, Long::sum);
                for (var row : rows) {
                    if (row.entities().isEmpty()) empty.increment();
                    for (var e : row.entities()) {
                        entities.merge(e.type(), 1L, Long::sum);
                        if (e.project() != null) disclosures.merge(e.project().state(), 1L, Long::sum);
                    }
                }
            } catch (CancellationException cancelled) {
                fail(remaining() <= 0 ? TIMEOUT : INFERENCE_FAILED);
            } catch (RuntimeException | LinkageError failure) {
                fail(INFERENCE_FAILED);
            }
        }
    }

    @Override public void conflict() { fallbacks.increment(); }

    private long count(Status status) { return outcomes.getOrDefault(status, 0L); }

    public Stats stats() {
        return new Stats(requests.sum(), texts.sum(), batches.sum(), count(COMPLETE), empty.sum(),
                count(QUEUE_FULL), count(TIMEOUT), count(INFERENCE_FAILED) + count(NATIVE_ERROR)
                + count(INVALID_ENTITY) + count(BATCH_MISMATCH) + count(FAILED) + count(UNAVAILABLE),
                count(TOO_LONG) + count(LIMIT_EXCEEDED), cancelled.sum(), fallbacks.sum(),
                workers.getQueue().size(), workers.getActiveCount(), peak.get(), queueTime.sum(),
                inferenceTime.sum(), Map.copyOf(entities), Map.copyOf(disclosures), Map.copyOf(outcomes),
                closeTimeout, released, overruns.sum(), overrunTime.sum(), backend.timings());
    }

    public synchronized void stopAccepting() {
        if (stopping) return;
        stopping = true;
        var pending = new ArrayList<Runnable>();
        workers.getQueue().drainTo(pending);
        for (var job : pending) ((Job) job).fail(CLOSING);
        workers.shutdown();
    }

    @Override public void close() {
        stopAccepting();
        try {
            if (workers.awaitTermination(5, SECONDS) && timer.awaitTermination(1, SECONDS)) return;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        closeTimeout = true;
        LoggerFactory.getLogger(AiDispatcher.class).warn("推理关闭等待超时，原生资源将在任务退出后释放");
    }
}
