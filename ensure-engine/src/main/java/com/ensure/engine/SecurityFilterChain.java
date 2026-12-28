package com.ensure.engine;

import com.ensure.contracts.SecurityAction;

import java.util.*;

public final class SecurityFilterChain {
    private final RuleRepository repository;
    private final List<SecurityFilter> filters;

    public SecurityFilterChain(RuleRepository repository, List<SecurityFilter> filters) {
        this.repository = Objects.requireNonNull(repository);
        this.filters = filters.stream().sorted(Comparator.comparingInt(SecurityFilter::order)).toList();
    }

    public static SecurityFilterChain standard(RuleRepository repository) {
        return new SecurityFilterChain(repository, List.of(new IpAccessFilter(), new UrlFilter(),
                new UserAgentFilter(), new QueryParameterFilter(), new RequestBodyFilter()));
    }

    public RuleRepository.Active active() {
        return repository.active();
    }

    /** 只读一次快照。后续 PASS 不清除告警，BLOCK 保留之前的命中。 */
    public SecurityDecision evaluate(SecurityRequestContext context) {
        return evaluate(context, repository.current());
    }

    public SecurityDecision evaluate(SecurityRequestContext context, RuleSnapshot snapshot) {
        var hits = new ArrayList<DetectionResult.Hit>();
        var action = SecurityAction.PASS;
        for (var filter : filters) {
            var result = filter.detect(context, snapshot);
            hits.addAll(result.hits());
            var current = result.action();
            if (current != SecurityAction.PASS) action = current;
            if (action == SecurityAction.BLOCK) break;
        }
        return new SecurityDecision(snapshot.version(), action, hits);
    }
}
