package com.ensure.contracts;

import java.time.Instant;
import java.util.UUID;

/** 只传递决策元数据，不携带规则表达式、请求内容或身份凭证。 */
public record SecurityEvent(UUID eventId, String requestId, String ruleId, RuleType ruleType,
                            RiskLevel riskLevel, SecurityAction action, Instant timestamp, long policyVersion,
                            Type eventType, long durationMs, int banDurationSeconds, String routeId,
                            Masking masking) {
    public enum Type {
        RULE_ALERT, RULE_BLOCK, RATE_LIMITED, IP_BANNED, IP_UNBANNED,
        SENSITIVE_DETECTED, DATA_MASKED, MASKING_FAILED, DATA_ACCESS_DENIED, ACCESS_GRANTED
    }

    public record Masking(SensitiveType sensitiveType, SensitivityLevel sensitivityLevel, int entityCount,
                          MaskAction maskAction, String policyId, DetectionSource detectionSource,
                          ProjectContext.State disclosure, String detectionStatus) {}

    public SecurityEvent(UUID eventId, String requestId, String ruleId, RuleType ruleType, RiskLevel riskLevel,
                         SecurityAction action, Instant timestamp, long policyVersion, Type eventType,
                         long durationMs, int banDurationSeconds, String routeId) {
        this(eventId, requestId, ruleId, ruleType, riskLevel, action, timestamp, policyVersion,
                eventType, durationMs, banDurationSeconds, routeId, null);
    }
}
