package com.ensure.engine;

import com.ensure.contracts.RuleType;
import com.ensure.contracts.SecurityRule;

import java.util.*;
import java.util.regex.Pattern;

public final class RuleSnapshot {
    record Compiled(SecurityRule rule, Pattern pattern, Set<String> allowedIps) {}

    private final long version;
    private final Map<RuleType, List<Compiled>> groups;

    RuleSnapshot(long version, Map<RuleType, List<Compiled>> compiled) {
        this.version = version;
        var result = new EnumMap<RuleType, List<Compiled>>(RuleType.class);
        compiled.forEach((type, rules) -> result.put(type, rules.stream()
                .sorted(Comparator.comparingInt((Compiled c) -> c.rule().priority())
                        .thenComparing(c -> c.rule().ruleId())).toList()));
        groups = Map.copyOf(result);
    }

    public int enabledCount() {
        return groups.values().stream().mapToInt(List::size).sum();
    }

    public long version() {
        return version;
    }

    List<Compiled> rules(RuleType type) {
        return groups.getOrDefault(type, List.of());
    }
}
