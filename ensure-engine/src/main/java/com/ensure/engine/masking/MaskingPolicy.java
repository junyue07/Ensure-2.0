package com.ensure.engine.masking;

import com.ensure.contracts.*;
import java.util.List;
import java.util.HashSet;
import java.util.regex.Pattern;

public record MaskingPolicy(String policyId, boolean enabled, int priority, List<SensitiveType> sensitiveTypes,
                            List<SensitivityLevel> sensitivityLevels, List<String> requiredPermissions,
                            List<AccessScene> accessScenes, boolean membershipRequired,
                            MaskAction action, String strategyId) {
    private static final Pattern CODE = Pattern.compile("[a-zA-Z][a-zA-Z0-9._:-]{0,63}");

    public MaskingPolicy {
        sensitiveTypes = distinct(sensitiveTypes);
        sensitivityLevels = distinct(sensitivityLevels);
        requiredPermissions = distinct(requiredPermissions);
        accessScenes = distinct(accessScenes);
        if (!CODE.matcher(policyId).matches() || priority < 0 || priority > 100_000 || sensitiveTypes.isEmpty()
                || sensitiveTypes.contains(SensitiveType.UNKNOWN) || sensitivityLevels.isEmpty()
                || sensitivityLevels.contains(SensitivityLevel.UNKNOWN) || accessScenes.isEmpty()
                || requiredPermissions.stream().anyMatch(p -> !CODE.matcher(p).matches())
                || (action == MaskAction.KEEP && requiredPermissions.isEmpty())
                || sensitiveTypes.stream().anyMatch(t -> !MaskingStrategyRegistry.supports(strategyId, t, action))) {
            throw new IllegalArgumentException("策略字段或策略与实体类型的组合无效");
        }
    }

    private static <T> List<T> distinct(List<T> values) {
        if (values.size() > 32 || new HashSet<>(values).size() != values.size()) {
            throw new IllegalArgumentException("策略属性数量超限或重复");
        }
        return List.copyOf(values);
    }

    boolean matches(SensitiveType type, SensitivityLevel level, AccessContext access) {
        return enabled && sensitiveTypes.contains(type) && sensitivityLevels.contains(level)
                && accessScenes.contains(access.scene()) && access.permissions().containsAll(requiredPermissions)
                && (!membershipRequired || access.projectMember())
                && (action != MaskAction.KEEP || access.fullAllowed());
    }
}
