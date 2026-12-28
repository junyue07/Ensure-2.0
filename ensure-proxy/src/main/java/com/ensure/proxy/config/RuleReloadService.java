package com.ensure.proxy.config;

import com.ensure.engine.RuleRepository;
import com.ensure.engine.SecurityFilterChain;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Instant;
import java.util.Arrays;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

public final class RuleReloadService implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(RuleReloadService.class);

    public record Status(long version, int enabledCount, Instant lastSuccess, Instant lastFailure,
                         long successes, long failures) {}

    private final RuleFileConfig config;
    private final RuleRepository repository;
    private final SecurityFilterChain chain;
    private final ScheduledExecutorService scheduler;
    private volatile Status status;
    private byte[] observed;

    /** 首次读取和编译必须成功，之后才构造过滤链并启动单线程轮询。 */
    public RuleReloadService(RuleFileConfig config) throws IOException {
        this.config = config;
        try {
            observed = JsonRuleLoader.read(config.path());
            var policy = JsonRuleLoader.parse(observed);
            repository = new RuleRepository(policy.version(), policy.rules(), policy.rateLimit(), policy.ban());
        } catch (IOException | RuntimeException invalid) {
            // 不把 Jackson 异常中的规则片段直接展示到启动日志。
            throw new IOException("规则文件读取或校验失败，请检查 rules.path、UTF-8、256 KiB 上限及规则字段（"
                    + invalid.getClass().getSimpleName() + "）", invalid);
        }
        chain = SecurityFilterChain.standard(repository);
        loaded();
        if (config.reloadEnabled()) {
            scheduler = Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().name("ensure-rule-reload").daemon(true).factory());
            scheduler.scheduleWithFixedDelay(this::checkForChanges, config.reloadIntervalMs(),
                    config.reloadIntervalMs(), TimeUnit.MILLISECONDS);
        } else {
            scheduler = null;
        }
    }

    public SecurityFilterChain chain() {
        return chain;
    }

    public Status status() {
        return status;
    }

    private void loaded() {
        var snapshot = repository.current();
        status = new Status(snapshot.version(), snapshot.enabledCount(), Instant.now(),
                status == null ? null : status.lastFailure(), status == null ? 1 : status.successes() + 1,
                status == null ? 0 : status.failures());
        LOG.info("规则加载成功 version={} enabledCount={}", status.version(), status.enabledCount());
    }

    /** 按路径重新打开文件，逐字节比较有界内容，兼容时间戳相同和原子替换。 */
    private void checkForChanges() {
        try {
            byte[] candidate = JsonRuleLoader.read(config.path());
            if (Arrays.equals(observed, candidate)) return;
            observed = candidate;
            var policy = JsonRuleLoader.parse(candidate);
            repository.replace(policy.version(), policy.rules(), policy.rateLimit(), policy.ban());
            loaded();
        } catch (IOException | RuntimeException failed) {
            var old = status;
            status = new Status(old.version(), old.enabledCount(), old.lastSuccess(),
                    Instant.now(), old.successes(), old.failures() + 1);
            LOG.warn("规则更新失败，保留版本 {}，错误类型 {}", old.version(), failed.getClass().getSimpleName());
        }
    }

    /** 关闭后不再轮询，等待在途读取退出。 */
    @Override
    public void close() {
        if (scheduler == null) return;
        scheduler.shutdownNow();
        scheduler.close();
    }
}
