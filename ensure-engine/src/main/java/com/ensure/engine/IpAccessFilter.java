package com.ensure.engine;

import com.ensure.contracts.RuleType;

public final class IpAccessFilter extends RuleFilter {
    public IpAccessFilter() {
        super(RuleType.IP, 10);
    }

    @Override
    String match(SecurityRequestContext context, RuleSnapshot.Compiled compiled) {
        // 白名单仅跳过此条 IP 规则，不改变其他规则和后续过滤器的执行。
        if (compiled.allowedIps().contains(context.clientIp())) return null;
        return compiled.pattern().matcher(context.clientIp()).matches() ? "clientIp" : null;
    }
}
