package com.ensure.proxy.config;

import com.ensure.engine.FieldResults.FailureMode;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.*;

/** 启动时固定保护范围。每个路由的指针都指向必需的字符串字段。 */
public record ResponsePolicy(boolean enabled, Map<String, List<String>> routes, int maxDepth, int maxNodes,
                             int maxFields, int maxTextLength, int maxTotalLength, int timeoutMs,
                             FailureMode failureMode) {
    public static final ResponsePolicy OFF = new ResponsePolicy(false, Map.of(), 32, 20_000,
            128, 8192, 65_536, 2000, FailureMode.ERROR);
    private static final Set<String> KEYS = Set.of("response.enabled", "response.routes", "response.max-depth",
            "response.max-nodes", "response.max-fields", "response.max-text-length", "response.max-total-length",
            "response.timeout-ms", "response.failure-mode");

    public ResponsePolicy {
        ProxyConfig.range("response.max-depth", maxDepth, 1, 128);
        ProxyConfig.range("response.max-nodes", maxNodes, 1, 100_000);
        ProxyConfig.range("response.max-fields", maxFields, 1, 1024);
        ProxyConfig.range("response.max-text-length", maxTextLength, 1, 1_048_576);
        ProxyConfig.range("response.max-total-length", maxTotalLength, 1, 2_097_152);
        ProxyConfig.range("response.timeout-ms", timeoutMs, 1, 60_000);
        Objects.requireNonNull(failureMode);
        if ((enabled && routes.isEmpty()) || routes.size() > 256) {
            throw new IllegalArgumentException("response.routes 启用时需配置 1 至 256 个路由");
        }
        var copy = new HashMap<String, List<String>>();
        routes.forEach((path, pointers) -> {
            if (!path.startsWith("/") || path.contains("?") || path.contains("#") || path.length() > 512
                    || pointers.isEmpty() || pointers.size() > maxFields
                    || new HashSet<>(pointers).size() != pointers.size()) {
                throw new IllegalArgumentException("response.routes 路径、字段数量或唯一性无效");
            }
            for (String pointer : pointers) {
                if (!pointer.startsWith("/") || pointer.length() > 1024) {
                    throw new IllegalArgumentException("response.routes 需要非根 JSON Pointer");
                }
                for (int i = 0; i < pointer.length(); i++) {
                    if (pointer.charAt(i) == '~' && (++i == pointer.length() || "01".indexOf(pointer.charAt(i)) < 0)) {
                        throw new IllegalArgumentException("response.routes 指针转义无效");
                    }
                }
            }
            copy.put(path, List.copyOf(pointers));
        });
        routes = Map.copyOf(copy);
    }

    static ResponsePolicy load(Properties props) {
        // 开关拼写错误不能静默退回到关闭保护的默认值。
        for (var key : props.stringPropertyNames()) {
            if (key.startsWith("response.") && !KEYS.contains(key)) {
                throw new IllegalArgumentException("未知的 response 配置项");
            }
        }
        boolean enabled = switch (props.getProperty("response.enabled", "false").strip()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("response.enabled 必须为 true 或 false");
        };
        FailureMode mode;
        try {
            mode = FailureMode.valueOf(props.getProperty("response.failure-mode", "ERROR").strip());
        } catch (IllegalArgumentException invalid) {
            throw new IllegalArgumentException("response.failure-mode 必须为 ERROR 或 HIDE");
        }
        return new ResponsePolicy(enabled, routes(props.getProperty("response.routes", "{}")),
                option(props, "response.max-depth", OFF.maxDepth),
                option(props, "response.max-nodes", OFF.maxNodes),
                option(props, "response.max-fields", OFF.maxFields),
                option(props, "response.max-text-length", OFF.maxTextLength),
                option(props, "response.max-total-length", OFF.maxTotalLength),
                option(props, "response.timeout-ms", OFF.timeoutMs), mode);
    }

    private static int option(Properties props, String key, int fallback) {
        return props.containsKey(key) ? ProxyConfig.number(props, key) : fallback;
    }

    private static Map<String, List<String>> routes(String json) {
        if (json.equals("{}")) return Map.of();
        var mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
        try {
            if (json.length() > 262_144) throw new IOException();
            var root = mapper.readTree(json);
            if (!root.isObject()) throw new IOException();
            var routes = new HashMap<String, List<String>>();
            for (var entry : root.properties()) {
                if (!entry.getValue().isArray()) throw new IOException();
                var pointers = new ArrayList<String>();
                for (var node : entry.getValue()) {
                    if (!node.isTextual()) throw new IOException();
                    pointers.add(node.textValue());
                }
                routes.put(entry.getKey(), pointers);
            }
            return routes;
        } catch (IOException invalid) {
            throw new IllegalArgumentException("response.routes 需要由路径映射到指针数组的 JSON 对象");
        }
    }
}
