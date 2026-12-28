package com.ensure.engine;

import com.ensure.contracts.*;

import java.util.List;

/** 同一过滤器可产生多个告警和一个终止命中，诊断只标明匹配位置。 */
public record DetectionResult(List<Hit> hits) {
    public record Hit(String ruleId, RuleType ruleType, RiskLevel riskLevel, SecurityAction action,
                      String filter, String reason) {}

    public DetectionResult {
        hits = List.copyOf(hits);
    }

    public SecurityAction action() {
        if (hits.stream().anyMatch(hit -> hit.action() == SecurityAction.BLOCK)) return SecurityAction.BLOCK;
        if (hits.stream().anyMatch(hit -> hit.action() == SecurityAction.ALERT)) return SecurityAction.ALERT;
        return SecurityAction.PASS;
    }
}
