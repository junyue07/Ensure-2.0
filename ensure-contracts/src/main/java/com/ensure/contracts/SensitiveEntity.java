package com.ensure.contracts;

/** 区间为原文 Unicode 码点的左闭右开偏移。规则基线不产生置信度评分。 */
public record SensitiveEntity(String entityId, String itemId, SensitiveType type,
                              int start, int end, DetectionSource detectionSource, ProjectContext project) {
    public SensitiveEntity(String entityId, String itemId, SensitiveType type, int start, int end,
                           DetectionSource detectionSource) {
        this(entityId, itemId, type, start, end, detectionSource, null);
    }
}
