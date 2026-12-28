package com.ensure.engine.ratelimit;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.ensure.engine.ratelimit.RateLimitResult.Outcome.*;

/** 由 TrafficControl 在对应 IP 的分段锁内调用。每个键仅保存已获配额的时间戳。 */
final class SlidingWindowRateLimiter {
    private record Key(String ip, String routeId) {}

    private static final class Window {
        private final long[] times;
        private int head;
        private int size;

        Window(int capacity) {
            times = new long[capacity];
        }

        void expire(long now, long span) {
            // 使用差值比较，即使 nanoTime 跨越 long 边界也能判断经过时间。
            while (size > 0 && now - times[head] >= span) {
                head = (head + 1) % times.length;
                size--;
            }
        }

        RateLimitResult acquire(long now, long span) {
            expire(now, span);
            if (size == times.length) {
                return new RateLimitResult(LIMITED, 0, span - (now - times[head]));
            }
            times[(head + size) % times.length] = now;
            size++;
            return new RateLimitResult(ALLOWED, times.length - size, 0);
        }
    }

    private final RateLimitPolicy policy;
    private final long span;
    private final Semaphore free;
    private final ConcurrentHashMap<Key, Window> windows = new ConcurrentHashMap<>();

    SlidingWindowRateLimiter(RateLimitPolicy policy) {
        this.policy = policy;
        span = TimeUnit.SECONDS.toNanos(policy.windowSeconds());
        free = new Semaphore(policy.maxTrackedKeys());
    }

    RateLimitResult acquire(String ip, String route, long now) {
        if (!policy.enabled()) return new RateLimitResult(ALLOWED, policy.maxRequests(), 0);
        var key = new Key(ip, route);
        var window = windows.get(key);
        if (window == null) {
            // 容量不足时拒绝新键，不驱逐活跃窗口，也不把系统容量不足记作用户违规。
            if (!free.tryAcquire()) return new RateLimitResult(CAPACITY, 0, TimeUnit.SECONDS.toNanos(1));
            window = new Window(policy.maxRequests());
            windows.put(key, window);
        }
        return window.acquire(now, span);
    }

    void cleanup(long now, Function<String, Object> lockFor) {
        windows.forEach((key, window) -> {
            synchronized (lockFor.apply(key.ip())) {
                window.expire(now, span);
                if (window.size == 0 && windows.remove(key, window)) free.release();
            }
        });
    }

    int size() { return windows.size(); }
}
