package com.ensure.engine.ratelimit;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** 活跃封禁和过期后的历史共用一个有界表。所有写入均持有对应 IP 的锁。 */
final class BanService {
    private record History(long started, int violations, int seconds, boolean active) {
        boolean banned(long now) {
            return active && now - started < TimeUnit.SECONDS.toNanos(seconds);
        }
    }

    private final BanPolicy policy;
    private final Semaphore free;
    private final long ttl;
    private final ConcurrentHashMap<String, History> history = new ConcurrentHashMap<>();

    BanService(BanPolicy policy) {
        this.policy = policy;
        free = new Semaphore(policy.maxTrackedIps());
        ttl = TimeUnit.SECONDS.toNanos(policy.historyTtlSeconds());
    }

    boolean banned(String ip, long now) {
        var item = history.get(ip);
        return item != null && item.banned(now);
    }

    TrafficControl.BanResult violate(String ip, long now) {
        if (!policy.enabled()) return TrafficControl.BanResult.NONE;
        var old = history.get(ip);
        if (old == null && !free.tryAcquire()) return TrafficControl.BanResult.FULL;
        int count = old == null || now - old.started >= ttl ? 1
                : old.violations == Integer.MAX_VALUE ? Integer.MAX_VALUE : old.violations + 1;
        int seconds = policy.durationSeconds(count);
        history.put(ip, new History(now, count, seconds, true));
        return new TrafficControl.BanResult(TrafficControl.BanOutcome.CREATED, seconds, count);
    }

    /** 到期和手动解除只产生一次状态转换，未过期的违规历史仍然保留。 */
    boolean release(String ip, long now, boolean manual) {
        var item = history.get(ip);
        if (item == null || (!manual && item.banned(now))) return false;
        if (now - item.started >= ttl) {
            history.remove(ip);
            free.release();
        } else if (item.active) {
            history.put(ip, new History(item.started, item.violations, item.seconds, false));
        }
        return item.active;
    }

    void cleanup(long now, Function<String, Object> lockFor, Runnable onExpiry) {
        for (String ip : history.keySet()) {
            boolean released;
            synchronized (lockFor.apply(ip)) {
                released = release(ip, now, false);
            }
            if (released) onExpiry.run();
        }
    }

    long active(long now) {
        return history.values().stream().filter(item -> item.banned(now)).count();
    }

    int size() { return history.size(); }
}
