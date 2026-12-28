package com.ensure.engine.masking;

import com.ensure.contracts.*;
import static com.ensure.contracts.MaskAction.HIDE;

public final class MaskingPolicyEngine {
    /** HIDE 是显式拒绝，不受优先级影响。其他策略按数字升序，同级动作冲突时隐藏。 */
    public MaskDecision decide(MaskingPolicySnapshot snapshot, SensitiveEntity entity, SensitivityLevel level,
                               AccessContext access) {
        if (!access.canReadRecord() || !access.fieldAllowed()) return hide(entity, snapshot, "DENIED");
        if (!snapshot.enabled() || entity.type() == null || entity.type() == SensitiveType.UNKNOWN
                || level == null || level == SensitivityLevel.UNKNOWN) {
            return hide(entity, snapshot, "UNCLASSIFIED");
        }
        MaskingPolicy winner = null;
        boolean conflict = false;
        for (var policy : snapshot.policies()) {
            if (!policy.matches(entity.type(), level, access)) continue;
            if (policy.action() == HIDE) return decision(entity, policy, "EXPLICIT_DENY", snapshot.version());
            if (winner == null) winner = policy;
            else if (winner.priority() == policy.priority() && !winner.strategyId().equals(policy.strategyId())) {
                conflict = true;
            }
        }
        if (winner == null || conflict) return hide(entity, snapshot, conflict ? "CONFLICT" : "DEFAULT");
        return decision(entity, winner, "MATCH", snapshot.version());
    }

    private static MaskDecision decision(SensitiveEntity entity, MaskingPolicy policy, String reason, long version) {
        return new MaskDecision(entity.entityId(), policy.action(), policy.strategyId(), policy.policyId(), reason, version);
    }

    private static MaskDecision hide(SensitiveEntity entity, MaskingPolicySnapshot snapshot, String reason) {
        return new MaskDecision(entity.entityId(), HIDE, "hide", null, reason, snapshot.version());
    }
}
