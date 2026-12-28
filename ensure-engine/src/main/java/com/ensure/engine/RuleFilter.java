package com.ensure.engine;

import com.ensure.contracts.RuleType;
import com.ensure.contracts.SecurityAction;

import java.util.ArrayList;

abstract class RuleFilter implements SecurityFilter {
    private final RuleType type;
    private final int order;

    RuleFilter(RuleType type, int order) {
        this.type = type;
        this.order = order;
    }

    public final String name() { return getClass().getSimpleName(); }
    public final int order() { return order; }

    /** 返回命中位置的固定名称，未命中返回 null。匹配器只在本次调用中使用。 */
    abstract String match(SecurityRequestContext context, RuleSnapshot.Compiled compiled);

    @Override
    public final DetectionResult detect(SecurityRequestContext context, RuleSnapshot snapshot) {
        var hits = new ArrayList<DetectionResult.Hit>();
        for (var compiled : snapshot.rules(type)) {
            var rule = compiled.rule();
            String field = match(context, compiled);
            if (field == null || rule.action() == SecurityAction.PASS) continue;
            hits.add(new DetectionResult.Hit(rule.ruleId(), type, rule.riskLevel(), rule.action(), name(), field));
            if (rule.action() == SecurityAction.BLOCK) break;
        }
        return new DetectionResult(hits);
    }
}
