package com.ensure.engine.masking;

import com.ensure.contracts.*;

import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

import static com.ensure.contracts.SecurityEvent.Type.*;

/** 只允许枚举、计数和受控策略标识进入审计队列，不传递候选对象、实体文本和身份。 */
final class MaskingAudit {
    private final SecurityEventPublisher publisher;
    private final LongAdder failures = new LongAdder();

    MaskingAudit(SecurityEventPublisher publisher) {
        this.publisher = java.util.Objects.requireNonNull(publisher);
    }

    long failures() { return failures.sum(); }

    record Batch(String requestId, long version, long startNanos) {}

    void emit(Batch batch, SecurityEvent.Type eventType, SensitiveEntity entity, SensitivityLevel level,
              MaskDecision decision) {
        emit(batch, eventType, entity, level, decision, null);
    }

    void emit(Batch batch, SecurityEvent.Type eventType, SensitiveEntity entity, SensitivityLevel level,
              MaskDecision decision, SensitiveDetector.Status status) {
        var metadata = new SecurityEvent.Masking(entity == null ? null : entity.type(), level, entity == null ? 0 : 1,
                decision == null ? MaskAction.HIDE : decision.action(), decision == null ? null : decision.policyId(),
                entity == null ? null : entity.detectionSource(),
                entity == null || entity.project() == null ? null : entity.project().state(),
                status == null ? null : status.name());
        var action = eventType == DATA_ACCESS_DENIED ? SecurityAction.BLOCK : SecurityAction.ALERT;
        try {
            publisher.publish(new SecurityEvent(UUID.randomUUID(), batch.requestId(), null, null, RiskLevel.MEDIUM,
                    action, Instant.now(), batch.version(), eventType,
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - batch.startNanos()), 0, null, metadata));
        } catch (RuntimeException ignored) {
            failures.increment();
        }
    }
}
