package com.ensure.engine.ratelimit;

public record RateLimitResult(Outcome outcome, int remaining, long retryAfterNanos) {
    public enum Outcome { NOT_CHECKED, ALLOWED, LIMITED, CAPACITY }

    public long retryAfterSeconds() {
        return Math.ceilDiv(retryAfterNanos, 1_000_000_000L);
    }
}
