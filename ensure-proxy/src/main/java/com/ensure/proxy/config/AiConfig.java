package com.ensure.proxy.config;

import java.nio.file.Path;

/** 资源预算启动时固定。模型目录相对于启动工作目录。 */
public record AiConfig(boolean enabled, String modelDirectory, int workerThreads, int queueCapacity,
                       int maxBatchSize, int timeoutMs, int intraOpThreads, int interOpThreads,
                       int maxProjects, int maxTokens) {
    public static final AiConfig OFF = new AiConfig(false, "./models", 2, 16, 8, 500, 4, 1, 32, 5120);

    public AiConfig {
        if (modelDirectory == null || modelDirectory.isBlank() || modelDirectory.length() > 1024) {
            throw new IllegalArgumentException("AI 模型目录无效");
        }
        Path.of(modelDirectory);
        ProxyConfig.range("workerThreads", workerThreads, 1, 8);
        ProxyConfig.range("queueCapacity", queueCapacity, 1, 128);
        ProxyConfig.range("maxBatchSize", maxBatchSize, 1, 16);
        ProxyConfig.range("timeoutMs", timeoutMs, 1, 10000);
        ProxyConfig.range("intraOpThreads", intraOpThreads, 1, 16);
        ProxyConfig.range("interOpThreads", interOpThreads, 1, 4);
        ProxyConfig.range("maxProjects", maxProjects, 1, 64);
        ProxyConfig.range("maxTokens", maxTokens, 1, 10240);
    }
}
