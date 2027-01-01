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
    private final ModelDetector model;
    private final SensitivityClassifier classifier = new SensitivityClassifier();
    private final MaskingPolicyEngine engine = new MaskingPolicyEngine();
    private final MaskingAudit audit;

    public PolicyBasedFieldProcessor(Supplier<MaskingPolicySnapshot> snapshots, AuthorizationContextProvider authorization,
                                     SensitiveDetector detector, SecurityEventPublisher publisher) {
        this(snapshots, authorization, detector, publisher, null);
    }

    public PolicyBasedFieldProcessor(Supplier<MaskingPolicySnapshot> snapshots, AuthorizationContextProvider authorization,
                                     SensitiveDetector detector, SecurityEventPublisher publisher, ModelDetector model) {
        this.model = model;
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
        return process(requestId, route, items, authorization);
    }

    /** 显式传入当前响应的授权映射，跨线程时仅携带本次请求的不可变属性。 */
    public CompletableFuture<List<FieldProcessingResult>> process(String requestId, String route,
            List<TextCandidate> items, AuthorizationContextProvider provider) {
        return process(requestId,route,items,provider,snapshots.get());
    }

    /** 网关可在请求入口固定策略，异步授权完成后不再读取最新版本。 */
    public CompletableFuture<List<FieldProcessingResult>> process(String requestId, String route,
            List<TextCandidate> items, AuthorizationContextProvider provider, MaskingPolicySnapshot pinned) {
        return process(requestId,route,items,provider,pinned,null);
    }

    /** 观察者只在当前调用有效，审计失败不得改变字段决定。 */
    public interface Observer {
        void field(TextCandidate item, AccessContext access, MaskAction action, String reason, List<Trace> traces);
    }
    private static void report(Observer observer,TextCandidate item,AccessContext access,MaskAction action,
                               String reason,List<Trace> traces) {
        if (observer != null) try { observer.field(item,access,action,reason,traces); }
        catch (RuntimeException ignored) { /* 审计隔离 */ }
    }

    public CompletableFuture<List<FieldProcessingResult>> process(String requestId, String route,
            List<TextCandidate> items, AuthorizationContextProvider provider, MaskingPolicySnapshot pinned, Observer observer) {
        var snapshot = pinned==null ? snapshots.get() : pinned;
        if (provider==null) provider=authorization;
        var batch = new MaskingAudit.Batch(requestId, snapshot.version(), System.nanoTime());
        var contexts = new HashMap<String, AccessContext>();
        var inputs = new ArrayList<SensitiveDetector.Input>();
        var results = new ArrayList<FieldProcessingResult>(items.size());
        var freeText = Set.copyOf(snapshot.textPaths().getOrDefault(route, List.of()));
        // 纯空数组没有业务记录，但不能因此绕开整个响应的访问检查。空指针表示根资源。
        if (items.isEmpty() && !access(provider, requestId, route, "").canReadRecord()) {
            audit.emit(batch, DATA_ACCESS_DENIED, null, null, null);
            return CompletableFuture.failedFuture(new RecordDenied());
        }
        for (var item : items) {
            var context = access(provider, requestId, route, item.fieldPath());
            if (!context.canReadRecord()) {
                report(observer,item,context,MaskAction.HIDE,"RECORD_DENIED",List.of());
                audit.emit(batch, DATA_ACCESS_DENIED, null, null, null);
                return CompletableFuture.failedFuture(new RecordDenied());
            }
            if (!context.fieldAllowed() || !snapshot.enabled()) {
                audit.emit(batch, DATA_ACCESS_DENIED, null, null, null);
                report(observer,item,context,MaskAction.HIDE,"DENIED",List.of());
                results.add(hidden(item));
                continue;
            }
            var declared = snapshot.declaredType(route, item.configuredPath());
            if ((declared == null && !freeText.contains(item.configuredPath()))
                    || item.originalText().length() > RuleSensitiveDetector.MAX_CHARS) {
                audit.emit(batch, MASKING_FAILED, null, null, null);
                report(observer,item,context,MaskAction.HIDE,"INVALID_INPUT",List.of());
                results.add(fallback(item));
                continue;
            }
            if (contexts.putIfAbsent(item.itemId(), context) != null) {
                throw new IllegalArgumentException("候选编号重复");
            }
            inputs.add(new SensitiveDetector.Input(item, declared));
        }
        if (inputs.isEmpty()) return CompletableFuture.completedFuture(List.copyOf(results));
        var rules = new ArrayList<SensitiveDetector.Input>();
        var targets = new ArrayList<TextCandidate>();
        for (var input : inputs) {
            var source = snapshot.source(route, input.item().configuredPath());
            if (source != MaskingPolicySnapshot.Source.MODEL_ONLY) rules.add(input);
            if (source != MaskingPolicySnapshot.Source.RULE_ONLY) targets.add(input.item());
        }
        var detections = new HashMap<String, SensitiveDetector.Result>();
        try {
            if (!rules.isEmpty()) detections.putAll(Map.copyOf(detector.detectBatch(List.copyOf(rules))));
            if (detections.size() != rules.size()
                    || rules.stream().anyMatch(i -> !detections.containsKey(i.item().itemId()))) {
                throw new IllegalArgumentException("识别批次异常");
            }
        } catch (RuntimeException failed) {
            audit.emit(batch, MASKING_FAILED, null, null, null);
            for (var input : inputs) report(observer,input.item(),contexts.get(input.item().itemId()),
                    MaskAction.HIDE,"RULE_FAILURE",List.of());
            return CompletableFuture.completedFuture(items.stream().map(PolicyBasedFieldProcessor::fallback).toList());
        }
        if (targets.isEmpty()) {
            return CompletableFuture.completedFuture(finish(batch, snapshot, contexts, inputs, detections, results, Set.of(),observer));
        }
        // thenApply 不会向上游传播取消。显式转发客户端断连和外层响应超时。
        var output = new CompletableFuture<List<FieldProcessingResult>>();
        try {
            var pending = model.submit(List.copyOf(targets));
            output.whenComplete((v, error) -> {
                if (output.isCancelled()) pending.cancel(false);
            });
            pending.whenComplete((predictions, error) -> {
                if (output.isDone()) return;
                try {
                    if (error != null || predictions.size() != targets.size()) {
                        throw new IllegalArgumentException("模型批次异常");
                    }
                    for (var item : targets) {
                        String id = item.itemId();
                        detections.merge(id, predictions.get(id), PolicyBasedFieldProcessor::combine);
                    }
                    output.complete(finish(batch, snapshot, contexts, inputs, detections, results, predictions.keySet(),observer));
                } catch (RuntimeException invalid) {
                    output.completeExceptionally(new IllegalStateException("模型批次处理失败"));
                }
            });
        } catch (RuntimeException unavailable) {
            output.completeExceptionally(new IllegalStateException("模型不可用"));
        }
        return output;
    }

    /** 保留规则和模型的所有保护要求，相同区间由 EntityRanges 去重，冲突时整字段隐藏。 */
    private static SensitiveDetector.Result combine(SensitiveDetector.Result rules, SensitiveDetector.Result model) {
        if (!model.complete()) return model;
        if (!rules.complete()) return rules;
        var all = new ArrayList<>(rules.entities());
        all.addAll(model.entities());
        return new SensitiveDetector.Result(SensitiveDetector.Status.COMPLETE, all);
    }

    private List<FieldProcessingResult> finish(MaskingAudit.Batch batch, MaskingPolicySnapshot snapshot,
            Map<String, AccessContext> contexts, List<SensitiveDetector.Input> inputs,
            Map<String, SensitiveDetector.Result> detections, List<FieldProcessingResult> results, Set<String> modelIds, Observer observer) {
        for (var input : inputs) {
            var item = input.item();
            var detection = detections.get(item.itemId());
            try {
                var traces = observer == null ? null : new ArrayList<Trace>();
                var access = contexts.get(item.itemId());
                var result = processField(batch,snapshot,input,access,detection,traces);
                results.add(result);
                if (traces!=null) report(observer,item,access,result.action(),reason(snapshot,result,traces),traces);
            } catch (RuntimeException invalid) {
                report(observer,item,contexts.get(item.itemId()),MaskAction.HIDE,
                        detection.complete()?"INVALID_ENTITY":modelIds.contains(item.itemId())
                                && detection.status()==SensitiveDetector.Status.TIMEOUT?"MODEL_TIMEOUT":detection.status().name(),List.of());
                if (modelIds.contains(item.itemId()) && detection.complete()) model.conflict();
                audit.emit(batch, MASKING_FAILED, null, null, null, detection.complete()
                        ? SensitiveDetector.Status.INVALID_ENTITY : detection.status());
                results.add(fallback(item));
            }
        }
        return List.copyOf(results);
    }

    private static AccessContext access(AuthorizationContextProvider provider, String requestId, String route, String pointer) {
        try {
            return Objects.requireNonNullElse(provider.resolve(requestId, route, pointer), AccessContext.ANONYMOUS);
        } catch (RuntimeException unavailable) {
            return AccessContext.ANONYMOUS;
        }
    }

    public record Trace(SensitiveEntity entity, MaskAction action, String policy, String reason, String basis) {}
    public record Preview(FieldProcessingResult field, List<Trace> traces, String reason) {}

    /** 仅用于隔离的虚构输入。复用同一组合、区间校验、策略和执行器，生产路径不创建明细。 */
    public Preview preview(MaskingPolicySnapshot snapshot, TextCandidate item, AccessContext access,
                           SensitiveDetector.Result rules, SensitiveDetector.Result predictions) {
        if (!snapshot.enabled() || !access.canReadRecord() || !access.fieldAllowed())
            return new Preview(hidden(item), List.of(), "DENIED");
        var detection = rules == null ? Objects.requireNonNull(predictions)
                : predictions == null ? rules : combine(rules, predictions);
        var traces = new ArrayList<Trace>();
        try {
            var field = processField(new MaskingAudit.Batch("lab", snapshot.version(), System.nanoTime()), snapshot,
                    new SensitiveDetector.Input(item, null), access, detection, traces);
            String reason = reason(snapshot,field,traces);
            return new Preview(field, List.copyOf(traces), reason);
        } catch (RuntimeException invalid) {
            return new Preview(fallback(item), List.of(), detection.complete() ? "INVALID_ENTITY" : detection.status().name());
        }
    }

    private String reason(MaskingPolicySnapshot snapshot,FieldProcessingResult field,List<Trace> traces) {
        if (field.fallback()) return "INVALID_FORMAT";
        if (traces.isEmpty()) return "EMPTY";
        if (snapshot.freeTextMode()==MaskingPolicySnapshot.FreeTextMode.STRICT && traces.getFirst().basis().equals("STRICT"))
            return "STRICT";
        return field.action()==MaskAction.HIDE ? "FIELD_HIDDEN" : "POLICY";
    }

    private FieldProcessingResult processField(MaskingAudit.Batch batch, MaskingPolicySnapshot snapshot,
                                                SensitiveDetector.Input input, AccessContext access,
                                                SensitiveDetector.Result detection, List<Trace> traces) {
        var item = input.item();
        String text = item.originalText();
        if (!detection.complete()) throw new IllegalStateException("识别未完成");
        var spans = EntityRanges.resolve(item, detection.entities(), input.declaredType());
        // 识别状态仅说明任务是否完成。只有策略显式选择 ENTITY_ONLY 才允许保留未识别片段。
        if (input.declaredType() == null && snapshot.freeTextMode() == MaskingPolicySnapshot.FreeTextMode.STRICT) {
            for (var span : spans) {
                var entity = span.entity();
                if (traces != null) traces.add(new Trace(entity, MaskAction.HIDE, null, "STRICT", "STRICT"));
                audit.emit(batch, SENSITIVE_DETECTED, entity, classifier.classify(entity.type(), access), null,
                        detection.status());
            }
            audit.emit(batch, DATA_MASKED, null, null, null, detection.status());
            return hidden(item);
        }
        if (spans.isEmpty()) {
            // 所有传入的指针都是强制保护字段。未检出与识别异常分开审计，均不放回原文。
            audit.emit(batch, DATA_MASKED, null, null, null, detection.status());
            return hidden(item);
        }
        var output = new StringBuilder(text.length());
        // 当前授权只绑定记录和字段，没有绑定到具体提及。多处项目不能共享一次公开或成员授权。
        boolean ambiguousGrant = input.declaredType() == null && (access.published() || access.projectMember())
                && spans.stream().filter(s -> s.entity().type() == SensitiveType.PROJECT).limit(2).count() > 1;
        boolean changed = false;
        boolean replaced = false;
        boolean invalidFormat = false;
        boolean hideField = false;
        int cursor = 0;
        for (var span : spans) {
            var entity = span.entity();
            var level = classifier.classify(entity.type(), access);
            var decision = engine.decide(snapshot, entity, level, access);
            boolean tightened = false;
            // 公开必须由业务方确认。模型只能收紧，不能把默认隐藏或规则替换提升为明文。
            if (level == SensitivityLevel.PUBLIC && entity.project() != null
                    && entity.project().state() != ProjectContext.State.DISCLOSED) {
                var restricted = engine.decide(snapshot, entity, SensitivityLevel.CONFIDENTIAL, access);
                if (restricted.action() == MaskAction.HIDE || decision.action() == MaskAction.KEEP) {
                    tightened = true;
                    decision = restricted;
                    level = SensitivityLevel.CONFIDENTIAL;
                }
            }
            if (ambiguousGrant && entity.type() == SensitiveType.PROJECT && decision.action() == MaskAction.KEEP) {
                decision = new MaskDecision(entity.entityId(), MaskAction.HIDE, "hide", null,
                        "AMBIGUOUS_PROJECT", snapshot.version());
            }
            String transformed = MaskingStrategyRegistry.apply(decision.strategyId(), entity.type(), decision.action(),
                    text.substring(span.from(), span.to()));
            if (decision.action() != MaskAction.HIDE && transformed.equals(FieldResults.HIDDEN)) {
                invalidFormat = true;
                decision = new MaskDecision(entity.entityId(), MaskAction.HIDE, "hide", decision.policyId(),
                        "INVALID_FORMAT", snapshot.version());
            }
            if (traces != null) {
                String tracedPolicy = decision.policyId();
                String basis = decision.reasonCode();
                if (access.scene() == AccessScene.EXPORT && basis.equals("EXPLICIT_DENY")) {
                    basis = "EXPORT_HIDE";
                } else if (entity.type() == SensitiveType.PROJECT && basis.equals("MATCH")) {
                    if (decision.action() == MaskAction.KEEP && snapshot.policies().stream()
                            .anyMatch(p -> p.membershipRequired() && p.policyId().equals(tracedPolicy))) {
                        basis = "MEMBER";
                    } else if (tightened) basis = "MODEL_RESTRICTED";
                    else if (!access.published()) basis = "NOT_PUBLIC";
                    else if (decision.action() == MaskAction.KEEP) basis = "PUBLIC_ALLOWED";
                }
                traces.add(new Trace(entity, decision.action(), decision.policyId(), decision.reasonCode(), basis));
            }
            audit.emit(batch, SENSITIVE_DETECTED, entity, level, decision, detection.status());
            // 显式拒绝和未匹配都覆盖整个字段，不能留下尚未识别的上下文片段。
            if (decision.action() == MaskAction.HIDE) hideField = true;
            output.append(text, cursor, span.from()).append(transformed);
            cursor = span.to();
            if (decision.action() != MaskAction.KEEP) {
                changed = true;
                replaced |= decision.action() == MaskAction.REPLACE;
                audit.emit(batch, DATA_MASKED, entity, level, decision);
            }
        }
        if (hideField) return invalidFormat ? fallback(item) : hidden(item);
        if (!changed) return new FieldProcessingResult(item.itemId(), ProcessingStatus.KEEP, null);
        String masked = output.append(text, cursor, text.length()).toString();
        if (masked.equals(FieldResults.HIDDEN) || masked.equals(text)) return hidden(item);
        return new FieldProcessingResult(item.itemId(), ProcessingStatus.REPLACE, masked,
                replaced ? MaskAction.REPLACE : MaskAction.PARTIAL, false);
    }

    private static FieldProcessingResult fallback(TextCandidate item) {
        return new FieldProcessingResult(item.itemId(),ProcessingStatus.HIDE,null,MaskAction.HIDE,true);
    }

    private static FieldProcessingResult hidden(TextCandidate item) {
        return new FieldProcessingResult(item.itemId(), ProcessingStatus.HIDE, null);
    }
}
