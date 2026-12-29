package com.ensure.engine.masking;

import com.ensure.contracts.*;
import com.ensure.engine.FieldProcessor;
import com.ensure.engine.FieldResults;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

import static com.ensure.contracts.SecurityEvent.Type.*;

public final class PolicyBasedFieldProcessor implements FieldProcessor {
    public static final class RecordDenied extends RuntimeException {}

    private final Supplier<MaskingPolicySnapshot> snapshots;
    private final AuthorizationContextProvider authorization;
    private final SensitiveDetector detector;
    private final SensitivityClassifier classifier = new SensitivityClassifier();
    private final MaskingPolicyEngine engine = new MaskingPolicyEngine();
    private final MaskingAudit audit;

    public PolicyBasedFieldProcessor(Supplier<MaskingPolicySnapshot> snapshots, AuthorizationContextProvider authorization,
                                     SensitiveDetector detector, SecurityEventPublisher publisher) {
        this.snapshots = Objects.requireNonNull(snapshots);
        this.authorization = Objects.requireNonNull(authorization);
        this.detector = Objects.requireNonNull(detector);
        audit = new MaskingAudit(publisher);
    }

    public long publicationFailures() { return audit.failures(); }

    @Override
    public CompletableFuture<List<FieldProcessingResult>> process(String requestId, List<TextCandidate> items) {
        return process(requestId, "/", items);
    }

    /** 在现有有界工作线程内执行本地基线。先核对每条记录，再执行检测，整批只读一次版本。 */
    @Override
    public CompletableFuture<List<FieldProcessingResult>> process(String requestId, String route, List<TextCandidate> items) {
        var snapshot = snapshots.get();
        var batch = new MaskingAudit.Batch(requestId, snapshot.version(), System.nanoTime());
        var contexts = new HashMap<String, AccessContext>();
        var inputs = new ArrayList<SensitiveDetector.Input>();
        var results = new ArrayList<FieldProcessingResult>(items.size());
        var freeText = Set.copyOf(snapshot.textPaths().getOrDefault(route, List.of()));
        // 纯空数组没有业务记录，但不能因此绕开整个响应的访问检查。空指针表示根资源。
        if (items.isEmpty() && !access(requestId, route, "").canReadRecord()) {
            audit.emit(batch, DATA_ACCESS_DENIED, null, null, null);
            return CompletableFuture.failedFuture(new RecordDenied());
        }
        for (var item : items) {
            var context = access(requestId, route, item.fieldPath());
            if (!context.canReadRecord()) {
                audit.emit(batch, DATA_ACCESS_DENIED, null, null, null);
                return CompletableFuture.failedFuture(new RecordDenied());
            }
            if (!context.fieldAllowed() || !snapshot.enabled()) {
                audit.emit(batch, DATA_ACCESS_DENIED, null, null, null);
                results.add(hidden(item));
                continue;
            }
            var declared = snapshot.declaredType(route, item.configuredPath());
            if ((declared == null && !freeText.contains(item.configuredPath()))
                    || item.originalText().length() > RuleSensitiveDetector.MAX_CHARS) {
                audit.emit(batch, MASKING_FAILED, null, null, null);
                results.add(hidden(item));
                continue;
            }
            if (contexts.putIfAbsent(item.itemId(), context) != null) {
                throw new IllegalArgumentException("候选编号重复");
            }
            inputs.add(new SensitiveDetector.Input(item, declared));
        }
        if (inputs.isEmpty()) return CompletableFuture.completedFuture(List.copyOf(results));
        Map<String, SensitiveDetector.Result> detections;
        try {
            detections = Map.copyOf(detector.detectBatch(List.copyOf(inputs)));
            if (!detections.keySet().equals(contexts.keySet())) throw new IllegalArgumentException("识别批次异常");
        } catch (RuntimeException failed) {
            audit.emit(batch, MASKING_FAILED, null, null, null);
            return CompletableFuture.completedFuture(items.stream().map(PolicyBasedFieldProcessor::hidden).toList());
        }
        for (var input : inputs) {
            var item = input.item();
            try {
                results.add(processField(batch, snapshot, input, contexts.get(item.itemId()), detections.get(item.itemId())));
            } catch (RuntimeException invalid) {
                audit.emit(batch, MASKING_FAILED, null, null, null);
                results.add(hidden(item));
            }
        }
        return CompletableFuture.completedFuture(List.copyOf(results));
    }

    private AccessContext access(String requestId, String route, String pointer) {
        try {
            return Objects.requireNonNullElse(authorization.resolve(requestId, route, pointer), AccessContext.ANONYMOUS);
        } catch (RuntimeException unavailable) {
            return AccessContext.ANONYMOUS;
        }
    }

    private FieldProcessingResult processField(MaskingAudit.Batch batch, MaskingPolicySnapshot snapshot,
                                                SensitiveDetector.Input input, AccessContext access,
                                                SensitiveDetector.Result detection) {
        var item = input.item();
        String text = item.originalText();
        if (!detection.complete()) throw new IllegalStateException("识别未完成");
        var spans = EntityRanges.resolve(item, detection.entities(), input.declaredType());
        // 识别状态仅说明任务是否完成。只有策略显式选择 ENTITY_ONLY 才允许保留未识别片段。
        if (input.declaredType() == null && snapshot.freeTextMode() == MaskingPolicySnapshot.FreeTextMode.STRICT) {
            for (var span : spans) {
                var entity = span.entity();
                audit.emit(batch, SENSITIVE_DETECTED, entity, classifier.classify(entity.type(), access), null);
            }
            audit.emit(batch, DATA_MASKED, null, null, null);
            return hidden(item);
        }
        if (spans.isEmpty()) {
            // 所有传入的指针都是强制保护字段。未检出与识别异常分开审计，均不放回原文。
            audit.emit(batch, DATA_MASKED, null, null, null);
            return hidden(item);
        }
        var output = new StringBuilder(text.length());
        boolean changed = false;
        boolean hideField = false;
        int cursor = 0;
        for (var span : spans) {
            var entity = span.entity();
            var level = classifier.classify(entity.type(), access);
            var decision = engine.decide(snapshot, entity, level, access);
            String transformed = MaskingStrategyRegistry.apply(decision.strategyId(), entity.type(), decision.action(),
                    text.substring(span.from(), span.to()));
            if (decision.action() != MaskAction.HIDE && transformed.equals(FieldResults.HIDDEN)) {
                decision = new MaskDecision(entity.entityId(), MaskAction.HIDE, "hide", decision.policyId(),
                        "INVALID_FORMAT", snapshot.version());
            }
            audit.emit(batch, SENSITIVE_DETECTED, entity, level, decision);
            // 显式拒绝和未匹配都覆盖整个字段，不能留下尚未识别的上下文片段。
            if (decision.action() == MaskAction.HIDE) hideField = true;
            output.append(text, cursor, span.from()).append(transformed);
            cursor = span.to();
            if (decision.action() != MaskAction.KEEP) {
                changed = true;
                audit.emit(batch, DATA_MASKED, entity, level, decision);
            }
        }
        if (hideField) return hidden(item);
        if (!changed) return new FieldProcessingResult(item.itemId(), ProcessingStatus.KEEP, null);
        String masked = output.append(text, cursor, text.length()).toString();
        if (masked.equals(FieldResults.HIDDEN) || masked.equals(text)) return hidden(item);
        return new FieldProcessingResult(item.itemId(), ProcessingStatus.REPLACE, masked);
    }

    private static FieldProcessingResult hidden(TextCandidate item) {
        return new FieldProcessingResult(item.itemId(), ProcessingStatus.HIDE, null);
    }
}
