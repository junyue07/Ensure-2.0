package com.ensure.engine.masking;

import com.ensure.contracts.SensitiveEntity;
import com.ensure.contracts.SensitiveType;
import com.ensure.contracts.TextCandidate;
import java.util.List;
import java.util.Map;
import java.util.HashMap;

@FunctionalInterface
public interface SensitiveDetector {
    /** 声明类型非空时，字段必须被识别为该类型的单个完整实体。 */
    Result detect(TextCandidate item, SensitiveType declaredType);

    record Input(TextCandidate item, SensitiveType declaredType) {}

    /** 一次响应只提交一个批次。基线逐项计算，将来可覆盖此方法按 itemId 批量返回。 */
    default Map<String, Result> detectBatch(List<Input> inputs) {
        var results = new HashMap<String, Result>();
        for (var input : inputs) {
            Result result;
            try {
                result = detect(input.item(), input.declaredType());
            } catch (RuntimeException failed) {
                result = Result.FAILED;
            }
            results.put(input.item().itemId(), result == null ? Result.FAILED : result);
        }
        return Map.copyOf(results);
    }

    enum Status {
        COMPLETE, INCOMPLETE, FAILED, INVALID_INPUT, TOO_LONG, LIMIT_EXCEEDED, QUEUE_FULL,
        TIMEOUT, UNAVAILABLE, NATIVE_ERROR, INFERENCE_FAILED, INVALID_ENTITY, BATCH_MISMATCH, CLOSING
    }

    record Result(Status status, List<SensitiveEntity> entities) {
        public Result {
            java.util.Objects.requireNonNull(status);
            entities = List.copyOf(entities);
        }
        /** 只表示识别过程正常结束，不证明文本中不存在遗漏的敏感信息。 */
        public boolean complete() { return status == Status.COMPLETE; }
        public static final Result INCOMPLETE = new Result(Status.INCOMPLETE, List.of());
        public static final Result FAILED = new Result(Status.FAILED, List.of());
    }
}
