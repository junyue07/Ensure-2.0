package com.ensure.proxy.config;

import java.nio.file.Path;

/** 相对路径始终基于启动进程的工作目录，独立于 JAR 和 properties 所在位置。 */
public record RuleFileConfig(Path path, boolean reloadEnabled, int reloadIntervalMs) {
    public RuleFileConfig {
        if (path == null || path.toString().isBlank()) throw new IllegalArgumentException("缺少 rules.path");
        path = path.toAbsolutePath().normalize();
        if (reloadIntervalMs <= 0) throw new IllegalArgumentException("rules.reload-interval-ms 必须为正整数");
    }
}
