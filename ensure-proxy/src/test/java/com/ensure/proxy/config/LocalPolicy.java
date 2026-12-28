package com.ensure.proxy.config;

import com.ensure.contracts.*;
import com.ensure.engine.RuleRepository;
import com.ensure.engine.SecurityFilterChain;

import java.util.List;

/** 阶段 03 的独立测试基准，避免开发者修改外部文件后改变旧测试的输入。 */
public final class LocalPolicy {
    private LocalPolicy() {}

    public static SecurityFilterChain create() {
        return SecurityFilterChain.standard(new RuleRepository(1, samples()));
    }

    static List<SecurityRule> samples() {
        return List.of(
                new SecurityRule("demo-path", "路径标记", RuleType.URL, true, 10,
                        "^/__ensure_demo_block__$", SecurityAction.BLOCK, RiskLevel.HIGH, "合成路径"),
                new SecurityRule("demo-query", "参数标记", RuleType.QUERY_PARAMETER, true, 10,
                        "ENSURE_DEMO_ALERT", SecurityAction.ALERT, RiskLevel.LOW, "合成参数"),
                new SecurityRule("demo-body", "正文标记", RuleType.REQUEST_BODY, true, 10,
                        "ENSURE_DEMO_BLOCK", SecurityAction.BLOCK, RiskLevel.HIGH, "合成正文")
        );
    }
}
