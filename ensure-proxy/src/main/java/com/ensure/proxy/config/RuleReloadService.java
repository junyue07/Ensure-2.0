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
    public static String instance() { return INSTANCE; }
    private static final String INSTANCE=java.util.UUID.randomUUID().toString();
    private final String statusRoot=System.getProperty("ensure.status","");
    private volatile boolean bound;
    public final SiteMetrics metrics;

    /** 仅由已成功监听的正式入口开启。回执与热更新在同一后台线程顺序执行。 */
    public void bound() {
        // 冷启动首次确认不能早于监听就绪。
        rules.attemptedAt=System.currentTimeMillis();
        if (masking!=null) masking.attemptedAt=rules.attemptedAt;
        metrics.start();
        bound=true;
    }

    private byte[] initial(Path path, HotConfig type) throws IOException {
        byte[] disk=HotConfig.read(path);
        if (statusRoot.isBlank()) return disk;
        HotConfig.Receipt last;
        try { last=HotConfig.receiptAt(type.receipt(Path.of(statusRoot),siteId)); }
        catch (Exception missing) { return disk; }
        // 管理端离线期间若重启，已明确拒绝的原文件只能使用摘要匹配的上一份有效内容。
        if ("REJECTED".equals(last.result()) && last.pathHash().equals(HotConfig.pathHash(path))
                && last.lastAttemptSha256().equals(HotConfig.hash(disk))) {
            byte[] backup=HotConfig.read(path.resolveSibling(path.getFileName()+".previous"));
            if (!last.loadedSha256().equals(HotConfig.hash(backup))) throw new IOException("上次有效配置不匹配");
            return backup;
        }
        return disk;
    }

    public RuleReloadService(RuleFileConfig config, Path maskingPath, ResponsePolicy response, boolean aiEnabled,
                             String siteId) throws IOException {
        this.siteId=siteId;
        metrics=new SiteMetrics(statusRoot,siteId,INSTANCE);
        this.aiEnabled = aiEnabled;
        final RuleRepository repository;
        try {
            byte[] initial = initial(config.path(),HotConfig.SECURITY_RULES);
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
                byte[] initial = initial(maskingPath,HotConfig.MASKING_POLICIES);
                var loaded = publishMask(initial, response);
                masking = new WatchedFile("masking", maskingPath, initial, loaded.version(), loaded.count(),
                        bytes -> publishMask(bytes, response));
            } catch (IOException | RuntimeException invalid) {
                throw new IOException("脱敏配置无效，请检查 masking.path、路由映射和策略字段", invalid);
            }
        } else {
            masking = null;
        }
        if (config.reloadEnabled() || !statusRoot.isBlank()) {
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("ensure-rule-reload").daemon(true).factory());
            if (!statusRoot.isBlank()) scheduler.scheduleWithFixedDelay(() -> {
                if (bound) metrics.flush();
            }, 500,5000,TimeUnit.MILLISECONDS);
            if (!statusRoot.isBlank()) scheduler.scheduleWithFixedDelay(()->{
                if (!bound) return;
                rules.report();
                if (masking!=null) masking.report();
            },250,1500,TimeUnit.MILLISECONDS);
            if (config.reloadEnabled()) scheduler.scheduleWithFixedDelay(() -> {
                rules.checkForChanges();
                if (masking != null) masking.checkForChanges();
            }, config.reloadIntervalMs(), config.reloadIntervalMs(), TimeUnit.MILLISECONDS);
        } else {
            scheduler = null;
        }
    }

    private Loaded publishMask(byte[] candidate, ResponsePolicy response) throws IOException {
        var next = HotConfig.mask(candidate,response,aiEnabled,currentMask.get());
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
    /** 实验只接受管理端已核验的加载摘要。与文件切换共用锁，推理前即释放。 */
    public MaskingPolicySnapshot confirmedMask(long version, String digest) {
        if (masking == null) return null;
        synchronized (masking) {
            var value = currentMask.get();
            return value.version() == version && masking.loaded.equals(digest) ? value : null;
        }
    }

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
        private String loaded, attempted, result="APPLIED", error="";
        private volatile long attemptedAt;
        private long attemptVersion;

        private void report() {
            if (statusRoot.isBlank() || !bound) return;
            try {
                var kind=name.equals("rules") ? HotConfig.SECURITY_RULES : HotConfig.MASKING_POLICIES;
                var process=ProcessHandle.current();
                var data=new HotConfig.Receipt(siteId,kind,INSTANCE,process.pid(),
                        process.info().startInstant().orElseThrow().toEpochMilli(),HotConfig.pathHash(path),
                        status.version(),loaded,attemptVersion,attempted,result,attemptedAt,System.currentTimeMillis(),error);
                HotConfig.write(kind.receipt(Path.of(statusRoot),siteId),data);
            } catch (Exception unavailable) {
                LOG.warn("siteId={} 配置回执暂不可写",siteId);
            }
        }

        WatchedFile(String name, Path path, byte[] initial, long version, int count, Loader loader) {
            this.name = name;
            this.path = path;
            this.loader = loader;
            observed = initial;
            loaded=attempted=HotConfig.hash(initial);
            attemptVersion=version;
            attemptedAt=System.currentTimeMillis();
            status = new Status(version, count, Instant.now(), null, 1, 0);
            logSuccess();
        }

        private void logSuccess() {
            LOG.info("siteId={} 配置加载成功 name={} version={} enabledCount={}", siteId,name, status.version(), status.enabledCount());
        }

        /** 比较字节而非时间戳。单个文件失效不影响另一份配置，也不打印配置片段。 */
        synchronized void checkForChanges() {
            var old = status;
            byte[] candidate=null;
            try {
                candidate = JsonRuleLoader.read(path);
                if (Arrays.equals(observed, candidate)) return;
                observed = candidate;
                attempted=HotConfig.hash(candidate);
                attemptedAt=System.currentTimeMillis();
                attemptVersion=0;
                // 管理端恢复了相同字节时无需再次发布或降低版本。
                if (loaded.equals(attempted) && !statusRoot.isBlank()) {
                    result="APPLIED";
                    error="";
                    attemptVersion=old.version();
                    report();
                    return;
                }
                attemptVersion=HotConfig.object(candidate).get("version").longValue();
                var next = loader.publish(candidate);
                attemptedAt=System.currentTimeMillis();
                loaded=attempted;
                result="APPLIED";
                error="";
                status = new Status(next.version(), next.count(), Instant.now(), old.lastFailure(),
                        old.successes() + 1, old.failures());
                logSuccess();
                report();
            } catch (IOException | RuntimeException failed) {
                if (candidate==null) {
                    observed=null;
                    attempted="";
                    attemptVersion=0;
                    attemptedAt=System.currentTimeMillis();
                }
                result="REJECTED";
                error=attempted.isEmpty() ? "READ_FAILED" : "INVALID_CONFIG";
                report();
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
        if (bound) metrics.flush();
    }
}
