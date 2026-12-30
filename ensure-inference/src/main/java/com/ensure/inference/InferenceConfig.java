package com.ensure.inference;

import java.nio.file.Path;
import java.util.Objects;

/** 上限按一次调用计算，序列上限由冻结协议规定。 */
public record InferenceConfig(Path models, int intraOpThreads, int interOpThreads,
                              int maxBatch, int maxProjects, int maxTokens) {
    public static final int LENGTH = 128;

    public InferenceConfig(Path models) {
        this(models, 6, 1, 16, 64, 10240);
    }

    public InferenceConfig {
        Objects.requireNonNull(models);
        if (intraOpThreads < 1 || intraOpThreads > 64 || interOpThreads < 1 || interOpThreads > 64
                || maxBatch < 1 || maxBatch > 64 || maxProjects < 1 || maxProjects > 128
                || maxTokens < 1 || maxTokens > 24576) {
            throw new IllegalArgumentException("推理线程或批次预算非法");
        }
    }
}
