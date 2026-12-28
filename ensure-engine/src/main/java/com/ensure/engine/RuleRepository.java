package com.ensure.engine;

import com.ensure.contracts.SecurityRule;
import com.ensure.engine.ratelimit.*;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

public final class RuleRepository {
    private final RuleCompiler compiler = new RuleCompiler();
    /** 不可变规则与同一版本的流量状态一起发布；旧请求继续持有原引用。 */
    public record Active(RuleSnapshot rules, TrafficControl traffic) {}
    private final AtomicReference<Active> current;
    private final LongSupplier nanos;

    public RuleRepository(long version, List<SecurityRule> rules) {
        this(version, rules, RateLimitPolicy.OFF, BanPolicy.OFF);
    }

    public RuleRepository(long version, List<SecurityRule> rules, RateLimitPolicy rate, BanPolicy ban) {
        this(version, rules, rate, ban, System::nanoTime);
    }

    public RuleRepository(long version, List<SecurityRule> rules, RateLimitPolicy rate, BanPolicy ban, LongSupplier nanos) {
        this.nanos = nanos;
        current = new AtomicReference<>(new Active(compiler.compile(version, rules),
                new TrafficControl(rate, ban, nanos)));
    }

    public Active active() {
        return current.get();
    }

    public RuleSnapshot current() {
        return active().rules();
    }

    /** 读请求不加锁。写入按版本串行化，编译失败时不触碰当前引用。 */
    public synchronized void replace(long version, List<SecurityRule> rules) {
        publish(version, rules, active().traffic());
    }

    public synchronized void replace(long version, List<SecurityRule> rules, RateLimitPolicy rate, BanPolicy ban) {
        var previous = active().traffic();
        publish(version, rules, previous.uses(rate, ban) ? previous : new TrafficControl(rate, ban, nanos));
    }

    private void publish(long version, List<SecurityRule> rules, TrafficControl traffic) {
        if (version <= current().version()) throw new IllegalArgumentException("版本必须递增");
        current.set(new Active(compiler.compile(version, rules), traffic));
    }
}
