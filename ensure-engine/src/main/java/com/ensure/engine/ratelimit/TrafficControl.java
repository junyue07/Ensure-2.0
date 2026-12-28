package com.ensure.engine.ratelimit;

import java.util.Objects;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/** 同一 IP 的查封、计数、建封在同一临界区完成，其他分段可并行处理。 */
public final class TrafficControl {
    public enum BanOutcome { NONE, ACTIVE, CREATED, CAPACITY }
    public record BanResult(BanOutcome outcome, int durationSeconds, int violations) {
        static final BanResult NONE = new BanResult(BanOutcome.NONE, 0, 0);
        static final BanResult ACTIVE = new BanResult(BanOutcome.ACTIVE, 0, 0);
        static final BanResult FULL = new BanResult(BanOutcome.CAPACITY, 0, 0);
    }

    public record Result(String routeId, RateLimitResult rate, BanResult ban, boolean expired) {
        public long retryAfterSeconds() {
            return Math.max(rate.retryAfterSeconds(), ban.durationSeconds());
        }
    }

    private final Object[] stripes = Stream.generate(Object::new).limit(128).toArray();
    private final RateLimitPolicy ratePolicy;
    private final BanPolicy banPolicy;
    private final SlidingWindowRateLimiter limiter;
    private final BanService bans;
    private final LongSupplier nanos;

    public TrafficControl(RateLimitPolicy rate, BanPolicy ban, LongSupplier nanos) {
        this.ratePolicy = rate;
        this.banPolicy = ban;
        this.nanos = Objects.requireNonNull(nanos);
        limiter = new SlidingWindowRateLimiter(rate);
        bans = new BanService(ban);
    }

    public boolean uses(RateLimitPolicy rate, BanPolicy ban) {
        return ratePolicy.equals(rate) && banPolicy.equals(ban);
    }

    private Object lockFor(String ip) {
        return stripes[ip.hashCode() & (stripes.length - 1)];
    }

    public Result check(String ip, String path) {
        if (ip.isBlank() || ip.length() > 45) throw new IllegalArgumentException("客户端地址无效");
        String route = ratePolicy.routeId(path);
        synchronized (lockFor(ip)) {
            long now = nanos.getAsLong();
            if (bans.banned(ip, now)) return new Result(route,
                    new RateLimitResult(RateLimitResult.Outcome.NOT_CHECKED, 0, 0), BanResult.ACTIVE, false);
            boolean expired = bans.release(ip, now, false);
            var rate = limiter.acquire(ip, route, now);
            var ban = rate.outcome() == RateLimitResult.Outcome.LIMITED ? bans.violate(ip, now) : BanResult.NONE;
            return new Result(route, rate, ban, expired);
        }
    }

    public boolean isBanned(String ip) {
        return bans.banned(ip, nanos.getAsLong());
    }

    public boolean unban(String ip) {
        synchronized (lockFor(ip)) {
            return bans.release(ip, nanos.getAsLong(), true);
        }
    }

    /** 周期清理与请求使用相同的分段锁，回调在锁外执行。 */
    public void cleanup(Runnable onExpiry) {
        long now = nanos.getAsLong();
        limiter.cleanup(now, this::lockFor);
        bans.cleanup(now, this::lockFor, onExpiry);
    }

    public long activeBans() { return bans.active(nanos.getAsLong()); }
    public int historySize() { return bans.size(); }
    public int windowKeys() { return limiter.size(); }
}
