package com.ensure.proxy.config;

import com.ensure.engine.RuleRepository;
import com.ensure.engine.SecurityFilterChain;
import com.ensure.engine.masking.MaskingPolicySnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public final class RuleReloadService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RuleReloadService.class);

    public record Status(long version, int enabledCount, Instant lastSuccess, Instant lastFailure,
                         long successes, long failures) {}

    private final SecurityFilterChain chain;
    private final ScheduledExecutorService scheduler;
    private final WatchedFile rules;
    private final WatchedFile masking;
    private final AtomicReference<MaskingPolicySnapshot> currentMask = new AtomicReference<>();
    private final boolean aiEnabled;

    public RuleReloadService(RuleFileConfig config) throws IOException {
        this(config, null, ResponsePolicy.OFF);
    }

    /** 两个文件独立校验和发布，共用原有的单线程轮询。启动前必须同时通过校验。 */
    public RuleReloadService(RuleFileConfig config, Path maskingPath, ResponsePolicy response) throws IOException {
        this(config, maskingPath, response, false);
    }

    public RuleReloadService(RuleFileConfig config, Path maskingPath, ResponsePolicy response, boolean aiEnabled)
            throws IOException {
        this(config,maskingPath,response,aiEnabled,"single");
    }

    private final String siteId;

    public RuleReloadService(RuleFileConfig config, Path maskingPath, ResponsePolicy response, boolean aiEnabled,
                             String siteId) throws IOException {
        this.siteId=siteId;
        this.aiEnabled = aiEnabled;
        final RuleRepository repository;
        try {
            byte[] initial = JsonRuleLoader.read(config.path());
            var policy = JsonRuleLoader.parse(initial);
            repository = new RuleRepository(policy.version(), policy.rules(), policy.rateLimit(), policy.ban());
            rules = new WatchedFile("rules", config.path(), initial, policy.version(), repository.current().enabledCount(),
                    candidate -> {
                        var update = JsonRuleLoader.parse(candidate);
                        repository.replace(update.version(), update.rules(), update.rateLimit(), update.ban());
                        return new Loaded(update.version(), repository.current().enabledCount());
                    });
        } catch (IOException | RuntimeException invalid) {
            throw new IOException("规则文件读取或校验失败，请检查 rules.path、UTF-8、256 KiB 上限及规则字段", invalid);
        }
        chain = SecurityFilterChain.standard(repository);
        if (maskingPath != null) {
            try {
                byte[] initial = JsonRuleLoader.read(maskingPath);
                var loaded = publishMask(initial, response);
                masking = new WatchedFile("masking", maskingPath, initial, loaded.version(), loaded.count(),
                        bytes -> publishMask(bytes, response));
            } catch (IOException | RuntimeException invalid) {
                throw new IOException("脱敏配置无效，请检查 masking.path、路由映射和策略字段", invalid);
            }
        } else {
            masking = null;
        }
        if (config.reloadEnabled()) {
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("ensure-rule-reload").daemon(true).factory());
            scheduler.scheduleWithFixedDelay(() -> {
                rules.checkForChanges();
                if (masking != null) masking.checkForChanges();
            }, config.reloadIntervalMs(), config.reloadIntervalMs(), TimeUnit.MILLISECONDS);
        } else {
            scheduler = null;
        }
    }

    private Loaded publishMask(byte[] candidate, ResponsePolicy response) throws IOException {
        var next = JsonRuleLoader.parseMasking(candidate, response);
        var old = currentMask.get();
        for (var route : next.textPaths().entrySet()) {
            for (var path : route.getValue()) {
                var source = next.source(route.getKey(), path);
                if (!aiEnabled && source != MaskingPolicySnapshot.Source.RULE_ONLY) {
                    throw new IOException("配置了模型字段但未开启 AI");
                }
                if (old != null && source != old.source(route.getKey(), path)
                        && source != MaskingPolicySnapshot.Source.HYBRID) {
                    throw new IOException("热更新不得移除已有识别来源");
                }
            }
        }
        if (old != null && next.version() <= old.version()) throw new IllegalArgumentException("脱敏版本必须递增");
        // 路径集合已与启动配置逐项核对。还要禁止热更新移除类型约束或把整字段改为自由文本。
        if (old != null && !old.fields().equals(next.fields())) {
            throw new IllegalArgumentException("变更保护字段类型或分类需要重启");
        }
        int enabled = next.enabled() ? (int) next.policies().stream().filter(p -> p.enabled()).count() : 0;
        currentMask.set(next);
        LOG.info("siteId={} 脱敏配置 version={} freeTextMode={}", siteId,next.version(), next.freeTextMode());
        return new Loaded(next.version(), enabled);
    }

    public record Snapshot(RuleRepository.Active active, MaskingPolicySnapshot masking) {}

    /** 规则和脱敏由同一调度线程分别发布。两次读取同一规则引用，确保存在共同的取样时刻。 */
    public Snapshot snapshot() {
        while (true) {
            var active=chain.active();
            var mask=currentMask.get();
            if (active==chain.active()) return new Snapshot(active,mask);
        }
    }

    public SecurityFilterChain chain() { return chain; }
    public Status status() { return rules.status; }
    public Status maskingStatus() { return masking == null ? null : masking.status; }
    public MaskingPolicySnapshot maskingSnapshot() { return currentMask.get(); }

    private record Loaded(long version, int count) {}
    @FunctionalInterface
    private interface Loader {
        Loaded publish(byte[] bytes) throws IOException;
    }

    private final class WatchedFile {
        private final String name;
        private final Path path;
        private final Loader loader;
        private volatile Status status;
        private byte[] observed;

        WatchedFile(String name, Path path, byte[] initial, long version, int count, Loader loader) {
            this.name = name;
            this.path = path;
            this.loader = loader;
            observed = initial;
            status = new Status(version, count, Instant.now(), null, 1, 0);
            logSuccess();
        }

        private void logSuccess() {
            LOG.info("siteId={} 配置加载成功 name={} version={} enabledCount={}", siteId,name, status.version(), status.enabledCount());
        }

        /** 比较字节而非时间戳。单个文件失效不影响另一份配置，也不打印配置片段。 */
        void checkForChanges() {
            var old = status;
            try {
                byte[] candidate = JsonRuleLoader.read(path);
                if (Arrays.equals(observed, candidate)) return;
                observed = candidate;
                var next = loader.publish(candidate);
                status = new Status(next.version(), next.count(), Instant.now(), old.lastFailure(),
                        old.successes() + 1, old.failures());
                logSuccess();
            } catch (IOException | RuntimeException failed) {
                status = new Status(old.version(), old.enabledCount(), old.lastSuccess(), Instant.now(),
                        old.successes(), old.failures() + 1);
                LOG.warn("siteId={} 配置更新失败 name={} 保留版本 {} 错误类型 {}", siteId,name, old.version(), failed.getClass().getSimpleName());
            }
        }
    }

    @Override
    public void close() {
        if (scheduler == null) return;
        scheduler.shutdownNow();
        scheduler.close();
    }
}
