package com.ensure.inference;

import com.ensure.contracts.SensitiveType;
import java.io.*;
import java.lang.management.*;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/** 仅用于本地 11B 初测。工作集采样在计时区间外进行。 */
public final class InferenceBenchmark {
    private static final List<String> INPUTS = List.of("今日会议议程调整，周五再讨论。",
            "星河计划已于上周向社会公开。", "星河计划已公开，云帆工程未公开。");

    private static void memory(String stage) throws Exception {
        var heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        var direct = ManagementFactory.getPlatformMXBeans(BufferPoolMXBean.class).stream()
                .filter(p -> p.getName().equals("direct")).mapToLong(BufferPoolMXBean::getMemoryUsed).sum();
        var ps = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "$p=[Diagnostics.Process]::GetProcessById(" + ProcessHandle.current().pid()
                        + "); $p.WorkingSet64; $p.PeakWorkingSet64; $p.PrivateMemorySize64").start();
        try (var reader = ps.inputReader()) {
            System.out.printf("%s heap/direct/working/peak/private MiB %.2f %.2f", stage, heap / 1048576., direct / 1048576.);
            for (int i = 0; i < 3; i++) System.out.printf(" %.2f", Long.parseLong(reader.readLine()) / 1048576.);
            System.out.println();
        }
        if (ps.waitFor() != 0) throw new IOException("工作集采样失败");
    }

    private static void require(boolean ok) {
        if (!ok) throw new IllegalStateException("推理结果异常或不一致");
    }

    private static void measure(Inference engine, int projects, int batch) {
        var input = Collections.nCopies(batch, INPUTS.get(projects));
        var expected = engine.inferBatch(input);
        require(expected.size() == batch && expected.stream().allMatch(r -> r.status() == InferenceResult.Status.OK
                && r.entities().stream().filter(e -> e.type() == SensitiveType.PROJECT).count() == projects));
        for (int i = 1; i < 8; i++) require(expected.equals(engine.inferBatch(input)));
        double[] times = new double[100];
        for (int i = 0; i < times.length; i++) {
            long start = System.nanoTime();
            var result = engine.inferBatch(input);
            times[i] = (System.nanoTime() - start) / 1e6;
            require(result.equals(expected));
        }
        Arrays.sort(times);
        System.out.printf("projects=%d batch=%d p50/95/99 ms %.2f %.2f %.2f texts/s %.2f%n",
                projects, batch, times[49], times[94], times[98], batch * 100000 / Arrays.stream(times).sum());
    }

    public static void main(String[] args) throws Exception {
        long startup = ManagementFactory.getRuntimeMXBean().getUptime();
        long start = System.nanoTime();
        var engine = new Inference(new InferenceConfig(Path.of(args[0])));
        try (engine) {
            long ready = System.nanoTime();
            var first = engine.infer(INPUTS.get(1));
            long done = System.nanoTime();
            require(first.status() == InferenceResult.Status.OK);
            System.out.printf("startup/init/first ms %d %.2f %.2f%n", startup, (ready-start)/1e6, (done-ready)/1e6);
            memory("loaded");
            for (int p = 0; p < INPUTS.size(); p++) {
                for (int b : new int[]{1,4,8}) measure(engine, p, b);
                memory("serial-" + p);
            }
            var reference = engine.inferBatch(INPUTS);
            require(reference.stream().allMatch(r -> r.status() == InferenceResult.Status.OK));
            try (var pool = Executors.newFixedThreadPool(4)) {
                for (int i = 1; i <= 3; i++) {
                    var futures = pool.invokeAll(Collections.nCopies(32, () -> engine.inferBatch(INPUTS)));
                    for (var f : futures) require(reference.equals(f.get()));
                    memory("parallel-" + i);
                }
            }
        }
        engine.close();
        require(engine.infer(INPUTS.getFirst()).status() == InferenceResult.Status.UNAVAILABLE);
        memory("closed");
    }
}
