package com.ensure.contracts;

import java.util.Map;
import java.util.Objects;

/** 项目提及的语义结果。分数未经校准，不代表访问授权。 */
public record ProjectContext(State state, Map<State, Double> scores) {
    public enum State { DISCLOSED, UNDISCLOSED, PLANNED, UNKNOWN }

    public ProjectContext {
        Objects.requireNonNull(state);
        scores = Map.copyOf(scores);
        if (scores.size() != State.values().length
                || scores.values().stream().anyMatch(v -> !Double.isFinite(v) || v < 0 || v > 1)
                || Math.abs(scores.values().stream().mapToDouble(Double::doubleValue).sum() - 1) > 1e-4
                || scores.values().stream().max(Double::compare).orElseThrow() > scores.get(state)) {
            throw new IllegalArgumentException("项目状态分数无效");
        }
    }
}
