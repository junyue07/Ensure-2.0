package com.ensure.engine;

import com.ensure.contracts.RuleType;

public final class UserAgentFilter extends RuleFilter {
    public UserAgentFilter() {
        super(RuleType.USER_AGENT, 30);
    }

    @Override
    String match(SecurityRequestContext context, RuleSnapshot.Compiled compiled) {
        for (String value : context.headers().getOrDefault("user-agent", java.util.List.of())) {
            if (compiled.pattern().matcher(value).find()) return "userAgent";
        }
        return null;
    }
}
