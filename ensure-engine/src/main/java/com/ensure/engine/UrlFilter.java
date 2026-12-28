package com.ensure.engine;

import com.ensure.contracts.RuleType;

public final class UrlFilter extends RuleFilter {
    public UrlFilter() {
        super(RuleType.URL, 20);
    }

    @Override
    String match(SecurityRequestContext context, RuleSnapshot.Compiled compiled) {
        return compiled.pattern().matcher(context.path()).find() ? "path" : null;
    }
}
