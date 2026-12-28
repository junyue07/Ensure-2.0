package com.ensure.contracts;

import java.util.Set;

/** 优先级数字越小越先执行。IP 例外只对携带该集合的规则生效。 */
public record SecurityRule(String ruleId, String ruleName, RuleType ruleType, boolean enabled,
                           int priority, String pattern, SecurityAction action, RiskLevel riskLevel,
                           String description, QueryTarget queryTarget, Set<String> allowedIps) {
    public enum QueryTarget { NAME, VALUE, BOTH }

    public SecurityRule {
        allowedIps = Set.copyOf(allowedIps);
    }

    public SecurityRule(String ruleId, String ruleName, RuleType ruleType, boolean enabled,
                        int priority, String pattern, SecurityAction action, RiskLevel riskLevel, String description) {
        this(ruleId, ruleName, ruleType, enabled, priority, pattern, action, riskLevel, description,
                QueryTarget.BOTH, Set.of());
    }
}
