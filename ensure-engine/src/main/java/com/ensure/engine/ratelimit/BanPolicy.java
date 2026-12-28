package com.ensure.engine.ratelimit;

public record BanPolicy(boolean enabled, int baseBanSeconds, int maxBanSeconds,
                        int historyTtlSeconds, int maxTrackedIps) {
    public static final BanPolicy OFF = new BanPolicy(false, 60, 3600, 86400, 10_000);

    public BanPolicy {
        if (baseBanSeconds < 1 || maxBanSeconds < baseBanSeconds || maxBanSeconds > 31_536_000
                || historyTtlSeconds < 1 || historyTtlSeconds > 31_536_000
                || maxTrackedIps < 1 || maxTrackedIps > 100_000) {
            throw new IllegalArgumentException("封禁时长或历史容量超出范围");
        }
    }

    public int durationSeconds(int count) {
        if (count <= 0) throw new IllegalArgumentException("违规次数必须为正");
        return (int) Math.min((long) baseBanSeconds * count, maxBanSeconds);
    }
}
