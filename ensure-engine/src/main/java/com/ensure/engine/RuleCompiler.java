package com.ensure.engine;

import com.ensure.contracts.RuleType;
import com.ensure.contracts.SecurityRule;

import java.util.*;
import java.util.regex.Pattern;

public final class RuleCompiler {
    public static final int MAX_RULES = 64;
    public static final int MAX_PATTERN = 128;
    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    /** 所有校验和编译都在发布前完成，包括禁用规则。 */
    public RuleSnapshot compile(long version, List<SecurityRule> rules) {
        if (version <= 0 || rules == null || rules.size() > MAX_RULES) {
            throw new IllegalArgumentException("策略版本必须为正且规则不能超过 " + MAX_RULES);
        }
        var ids = new HashSet<String>();
        var groups = new EnumMap<RuleType, List<RuleSnapshot.Compiled>>(RuleType.class);
        for (var rule : rules) {
            if (rule == null || rule.ruleId() == null || !ID.matcher(rule.ruleId()).matches()
                    || !ids.add(rule.ruleId())) throw new IllegalArgumentException("规则 ID 非法或重复");
            if (rule.ruleName() == null || rule.ruleName().isBlank() || rule.ruleType() == null
                    || rule.action() == null || rule.riskLevel() == null || rule.priority() < 0
                    || rule.queryTarget() == null || rule.pattern() == null || rule.pattern().isBlank()
                    || rule.pattern().length() > MAX_PATTERN) throw new IllegalArgumentException("规则字段不合法");
            if (rule.allowedIps().size() > 64 || (!rule.allowedIps().isEmpty() && rule.ruleType() != RuleType.IP)) {
                throw new IllegalArgumentException("IP 例外只能用于单条 IP 规则，最多 64 个");
            }
            var exceptions = new HashSet<String>();
            for (String ip : rule.allowedIps()) exceptions.add(IpAddress.canonical(ip));
            Pattern pattern;
            if (rule.ruleType() == RuleType.IP) {
                // 允许 IPv4 末段通配，例外清单仍须逐个给出完整地址。
                if (rule.pattern().endsWith(".*")) {
                    String prefix = rule.pattern().substring(0, rule.pattern().length() - 1);
                    if (prefix.contains(":")) throw new IllegalArgumentException("仅 IPv4 末段允许通配");
                    IpAddress.canonical(prefix + "0");
                    pattern = Pattern.compile(Pattern.quote(prefix) + "[0-9]{1,3}");
                } else {
                    pattern = Pattern.compile(IpAddress.canonical(rule.pattern()), Pattern.LITERAL);
                }
            } else {
                validateExpression(rule.pattern());
                pattern = Pattern.compile(rule.pattern());
            }
            if (rule.enabled()) groups.computeIfAbsent(rule.ruleType(), ignored -> new ArrayList<>())
                    .add(new RuleSnapshot.Compiled(rule, pattern, Set.copyOf(exceptions)));
        }
        return new RuleSnapshot(version, groups);
    }

    /** 仅允许固定宽度的匹配单元和首尾锚点，拒绝量词、分组、分支、回溯引用等。 */
    private static void validateExpression(String text) {
        boolean consumes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if ((c == '^' && i == 0) || (c == '$' && i == text.length() - 1)) continue;
            if (c == '\\') {
                if (++i == text.length() || "\\.^$*+?{}[]()|dDwWsS".indexOf(text.charAt(i)) < 0) {
                    throw new IllegalArgumentException("不支持的转义");
                }
            } else if ("^$*+?{}[]()|".indexOf(c) >= 0) {
                throw new IllegalArgumentException("仅允许固定宽度的正则子集");
            }
            consumes = true;
        }
        if (!consumes) throw new IllegalArgumentException("规则不能只包含锚点");
    }
}
