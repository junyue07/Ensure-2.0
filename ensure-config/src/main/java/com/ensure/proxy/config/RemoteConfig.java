package com.ensure.proxy.config;

import com.ensure.contracts.AccessScene;
import java.util.*;

/** 授权目标和业务上游必须是同一可信源站，仅允许固定的内部路径。 */
public record RemoteConfig(String origin, String path, String cookie, int connectMs, int timeoutMs,
                           int maxResources, int maxBytes, int concurrency, String failureMode,
                           Map<String,Route> routes, Set<String> publicPaths) {
    public enum Type { PROJECT, STUDENT }
    public record Route(Type resourceType, String idField, AccessScene scene) {
        public Route {
            if (!idField.matches("[a-zA-Z][a-zA-Z0-9_]{0,63}") || scene!=AccessScene.VIEW)
                throw new IllegalArgumentException("只允许配置只读资源");
        }
    }
    public RemoteConfig {
        routes=Map.copyOf(routes);
        publicPaths=Set.copyOf(publicPaths);
        ProxyConfig.range("connectMs",connectMs,1,10000);
        ProxyConfig.range("timeoutMs",timeoutMs,1,10000);
        ProxyConfig.range("maxResources",maxResources,1,32);
        ProxyConfig.range("maxBytes",maxBytes,256,262144);
        ProxyConfig.range("concurrency",concurrency,1,64);
        if (!"DENY".equals(failureMode) || !cookie.matches("[A-Za-z0-9_-]{1,64}")
                || !path.matches("/internal(/[a-zA-Z0-9_-]+)+") || routes.isEmpty()
                || !Collections.disjoint(routes.keySet(),publicPaths)
                || routes.keySet().stream().anyMatch(p->!p.matches("/api(/[a-zA-Z0-9_-]+)+"))
                || publicPaths.stream().anyMatch(p->!p.matches("(/[a-zA-Z0-9_-]+)+") || p.startsWith("/internal/"))) {
            throw new IllegalArgumentException("远程授权契约错误");
        }
    }

    void validate(ResponsePolicy policy) {
        if (!policy.enabled() || !routes.keySet().equals(policy.routes().keySet()) || timeoutMs>=policy.timeoutMs())
            throw new IllegalArgumentException("远程授权与保护路由或时限不一致");
        routes.forEach((key,route)->{
            var fields=policy.routes().get(key);
            var required = route.resourceType()==Type.PROJECT ? Set.of("/data/*/description")
                    : Set.of("/data/*/studentId","/data/*/email");
            if (!fields.containsAll(required) || fields.stream().anyMatch(f->!f.startsWith("/data/*/")))
                throw new IllegalArgumentException("必须声明资源数组保护字段");
        });
    }
}
