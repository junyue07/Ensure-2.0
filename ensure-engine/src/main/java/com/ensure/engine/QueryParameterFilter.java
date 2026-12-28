package com.ensure.engine;

import com.ensure.contracts.RuleType;
import com.ensure.contracts.SecurityRule.QueryTarget;

public final class QueryParameterFilter extends RuleFilter {
    public QueryParameterFilter() {
        super(RuleType.QUERY_PARAMETER, 40);
    }

    @Override
    String match(SecurityRequestContext context, RuleSnapshot.Compiled compiled) {
        var target = compiled.rule().queryTarget();
        for (var entry : context.queryParameters().entrySet()) {
            if (target != QueryTarget.VALUE && compiled.pattern().matcher(entry.getKey()).find()) return "queryName";
            if (target != QueryTarget.NAME) {
                for (String value : entry.getValue()) {
                    if (compiled.pattern().matcher(value).find()) return "queryValue";
                }
            }
        }
        return null;
    }
}
