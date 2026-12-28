package com.ensure.engine;

import com.ensure.contracts.RuleType;

public final class RequestBodyFilter extends RuleFilter {
    public RequestBodyFilter() {
        super(RuleType.REQUEST_BODY, 50);
    }

    @Override
    String match(SecurityRequestContext context, RuleSnapshot.Compiled compiled) {
        return context.bodyText().filter(text -> compiled.pattern().matcher(text).find()).isPresent()
                ? "body" : null;
    }
}
