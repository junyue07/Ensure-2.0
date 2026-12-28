package com.ensure.engine;

import com.ensure.contracts.SecurityAction;

import java.util.List;

public record SecurityDecision(long policyVersion, SecurityAction action, List<DetectionResult.Hit> hits) {
    public SecurityDecision {
        hits = List.copyOf(hits);
    }
}
