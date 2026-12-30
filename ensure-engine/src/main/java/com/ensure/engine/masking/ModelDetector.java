package com.ensure.engine.masking;

import com.ensure.contracts.TextCandidate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/** 每个响应最多一个模型批次，只包含通过授权的目标字段。取消须传至排队任务。 */
@FunctionalInterface
public interface ModelDetector {
    CompletableFuture<Map<String, SensitiveDetector.Result>> submit(List<TextCandidate> items);

    default void conflict() {}
}
