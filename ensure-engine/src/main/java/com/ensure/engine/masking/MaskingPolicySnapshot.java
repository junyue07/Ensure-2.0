package com.ensure.engine.masking;

import com.ensure.contracts.MaskAction;
import com.ensure.contracts.SensitiveType;
import java.util.*;

/** 字段声明和决策规则一起切换，任何一个响应批次只使用同一份快照。 */
public record MaskingPolicySnapshot(long version, boolean enabled, MaskAction defaultAction,
                                    Map<String, Map<String, SensitiveType>> fields,
                                    Map<String, List<String>> textPaths,
                                    List<MaskingPolicy> policies, FreeTextMode freeTextMode,
                                    Map<String, Map<String, Source>> sources) {
    public enum FreeTextMode { STRICT, ENTITY_ONLY }
    public enum Source { RULE_ONLY, MODEL_ONLY, HYBRID }

    public MaskingPolicySnapshot(long version, boolean enabled, MaskAction defaultAction,
                                 Map<String, Map<String, SensitiveType>> fields,
                                 Map<String, List<String>> textPaths, List<MaskingPolicy> policies, FreeTextMode mode) {
        this(version, enabled, defaultAction, fields, textPaths, policies, mode, Map.of());
    }

    public MaskingPolicySnapshot(long version, boolean enabled, MaskAction defaultAction,
                                 Map<String, Map<String, SensitiveType>> fields,
                                 Map<String, List<String>> textPaths, List<MaskingPolicy> policies) {
        this(version, enabled, defaultAction, fields, textPaths, policies, FreeTextMode.STRICT);
    }

    public MaskingPolicySnapshot {
        Objects.requireNonNull(freeTextMode);
        if (version < 1 || defaultAction != MaskAction.HIDE || policies.size() > 128 || fields.size() > 256) {
            throw new IllegalArgumentException("脱敏版本、默认动作或配置规模无效");
        }
        var mapped = new HashMap<String, Map<String, SensitiveType>>();
        fields.forEach((route, entries) -> {
            if (!route.startsWith("/") || route.length() > 512 || entries.isEmpty() || entries.size() > 1024
                    || entries.containsValue(SensitiveType.UNKNOWN)) {
                throw new IllegalArgumentException("字段映射不合法");
            }
            for (var path : entries.keySet()) {
                if (!path.startsWith("/") || path.length() > 1024) throw new IllegalArgumentException("字段路径不合法");
            }
            mapped.put(route, Map.copyOf(entries));
        });
        fields = Map.copyOf(mapped);
        var texts = new HashMap<String, List<String>>();
        textPaths.forEach((route, paths) -> {
            if (paths.isEmpty() || paths.size() > 1024 || new HashSet<>(paths).size() != paths.size()
                    || paths.stream().anyMatch(mapped.getOrDefault(route, Map.of())::containsKey)) {
                throw new IllegalArgumentException("自由文本路径为空、重复或与整字段冲突");
            }
            texts.put(route, List.copyOf(paths));
        });
        textPaths = Map.copyOf(texts);
        var checked = new HashMap<String, Map<String, Source>>();
        sources.forEach((route, entries) -> {
            if (entries.isEmpty() || !texts.getOrDefault(route, List.of()).containsAll(entries.keySet())) {
                throw new IllegalArgumentException("识别来源只能绑定已配置的自由文本路径");
            }
            checked.put(route, Map.copyOf(entries));
        });
        sources = Map.copyOf(checked);
        if (policies.stream().map(MaskingPolicy::policyId).distinct().count() != policies.size()) {
            throw new IllegalArgumentException("脱敏策略 ID 重复");
        }
        policies = policies.stream().sorted(Comparator.comparingInt(MaskingPolicy::priority)
                .thenComparing(MaskingPolicy::policyId)).toList();
    }

    public SensitiveType declaredType(String route, String path) {
        return fields.getOrDefault(route, Map.of()).get(path);
    }

    public Source source(String route, String path) {
        return sources.getOrDefault(route, Map.of()).getOrDefault(path, Source.RULE_ONLY);
    }
}
