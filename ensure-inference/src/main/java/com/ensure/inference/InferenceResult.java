package com.ensure.inference;

import com.ensure.contracts.SensitiveType;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;
import java.util.Map;

public record InferenceResult(Status status, List<Entity> entities) {
    public enum Status { OK, INVALID_INPUT, TOO_LONG, LIMIT_EXCEEDED, UNAVAILABLE, INFERENCE_FAILED, NATIVE_ERROR }
    public enum Disclosure { DISCLOSED, UNDISCLOSED, PLANNED, UNKNOWN }

    public InferenceResult {
        entities = List.copyOf(entities);
    }

    /** 码点区间相对于原文。非项目没有公开状态。分数未经校准。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Entity(SensitiveType type, int start, int end, String surface,
                         Disclosure disclosure, Map<Disclosure, Double> scores) {
        public Entity {
            if (scores != null) scores = Map.copyOf(scores);
        }

        @Override public String toString() { return type + "[" + start + "," + end + ")"; }
    }
}
