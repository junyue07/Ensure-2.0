package com.ensure.contracts;

public record MaskDecision(String entityId, MaskAction action, String strategyId, String policyId,
                           String reasonCode, long policyVersion) {}
