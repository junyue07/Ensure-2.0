package com.ensure.proxy.config;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

public final class TestConfigFiles {
    private TestConfigFiles() {}

    public static AiConfig ai(String name) throws IOException {
        var c = JsonRuleLoader.ai(Path.of("../config", name));
        return new AiConfig(c.enabled(), Path.of("..").resolve(c.modelDirectory()).toString(),
                c.workerThreads(), c.queueCapacity(), c.maxBatchSize(), c.timeoutMs(),
                c.intraOpThreads(), c.interOpThreads(), c.maxProjects(), c.maxTokens());
    }

    public static ResponsePolicy demoResponse() throws IOException {
        return demoResponse("proxy-ai.example.properties");
    }

    public static ResponsePolicy demoResponse(String file) throws IOException {
        var props = new java.util.Properties();
        try (var reader = Files.newBufferedReader(Path.of("../config", file))) {
            props.load(reader);
        }
        return ResponsePolicy.load(props);
    }

    /** Windows 轮询期间可能短暂占用目标文件。只重试同一次原子移动，持续失败仍抛出原异常。 */
    public static void replace(Path source, Path target) throws IOException {
        long start = System.nanoTime();
        while (true) {
            try {
                Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException busy) {
                if (Thread.currentThread().isInterrupted() || System.nanoTime() - start >= TimeUnit.SECONDS.toNanos(1)) {
                    throw busy;
                }
                LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(5));
            }
        }
    }
}
