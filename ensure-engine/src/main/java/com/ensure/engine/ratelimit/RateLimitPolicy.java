package com.ensure.engine.ratelimit;

import java.util.Map;
import java.util.regex.Pattern;

public record RateLimitPolicy(boolean enabled, int windowSeconds, int maxRequests, Scope scope,
                              int maxTrackedKeys, Map<String, String> routes) {
    public enum Scope { IP, IP_ROUTE }
    public static final RateLimitPolicy OFF = new RateLimitPolicy(false, 30, 100, Scope.IP, 10_000, Map.of());
    private static final Pattern ROUTE_ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    public RateLimitPolicy {
        if (scope == null || windowSeconds < 1 || windowSeconds > 86400 || maxRequests < 1
                || maxRequests > 10_000 || maxTrackedKeys < 1 || maxTrackedKeys > 100_000
                || (long) maxRequests * maxTrackedKeys > 4_000_000) {
            throw new IllegalArgumentException("限流参数超出范围，时间戳总容量上限为 400 万");
        }
        routes = Map.copyOf(routes);
        if (routes.size() > 256) throw new IllegalArgumentException("路由数超过 256");
        routes.forEach((path, id) -> {
            if (!path.startsWith("/") || path.length() > 512 || path.contains("?")
                    || !ROUTE_ID.matcher(id).matches() || id.equals("other")) {
                throw new IllegalArgumentException("路由路径或标识不合法");
            }
        });
    }

    /** 只有配置值可以进入窗口键，所有未匹配路径归到同一组。 */
    String routeId(String path) {
        return scope == Scope.IP ? null : routes.getOrDefault(path, "other");
    }
}
