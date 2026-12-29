package com.ensure.engine.masking;

import com.ensure.contracts.*;
import com.ensure.engine.FieldResults;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.ensure.contracts.AccessScene.*;
import static com.ensure.contracts.MaskAction.*;
import static com.ensure.contracts.SensitiveType.*;
import static com.ensure.contracts.SensitivityLevel.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static org.junit.jupiter.api.Assertions.*;

class PolicyBasedFieldProcessorTest {
    private static final TextCandidate ITEM = new TextCandidate("x", "/notes", "notes", "🙂林禾周明");
    private static final AccessContext USER = access(true, true, true);
    private static final MaskingPolicy PART = policy("part", 20, PARTIAL, "person");
    private final List<SecurityEvent> events = new CopyOnWriteArrayList<>();

    private static AccessContext access(boolean record, boolean field, boolean full) {
        return new AccessContext(true, "resource", "project", false, false, VIEW,
                Set.of("read"), record, field, full);
    }

    private static MaskingPolicy policy(String id, int priority, MaskAction action, String strategy) {
        return new MaskingPolicy(id, true, priority, List.of(PERSON), List.of(INTERNAL), List.of("read"),
                List.of(VIEW), false, action, strategy);
    }

    private static MaskingPolicySnapshot snapshot(long version, MaskingPolicy... policies) {
        return new MaskingPolicySnapshot(version, true, HIDE, Map.of(), Map.of("/", List.of("/notes")),
                List.of(policies), MaskingPolicySnapshot.FreeTextMode.ENTITY_ONLY);
    }

    private SensitiveEntity entity(String id, int from, int to) {
        return new SensitiveEntity(id, "x", PERSON, from, to, DetectionSource.FIELD_RULE);
    }

    private SensitiveDetector spans(SensitiveEntity... entities) {
        return (item, type) -> new SensitiveDetector.Result(SensitiveDetector.Status.COMPLETE, List.of(entities));
    }

    private String process(SensitiveDetector detector, AccessContext user, MaskingPolicy... policies) {
        var processor = new PolicyBasedFieldProcessor(() -> snapshot(1, policies), (id, r, p) -> user,
                detector, events::add);
        return resolve(processor, "demo", ITEM);
    }

    private String resolve(PolicyBasedFieldProcessor processor, String id, TextCandidate item) {
        var items = List.of(item);
        return FieldResults.resolve(items, processor.process(id, items).join(),
                FieldResults.FailureMode.ERROR).getFirst();
    }

    @Test void reversedAdjacentAndDuplicateEntitiesUseOriginalPositions() {
        var detector = spans(entity("b", 3, 5), entity("a", 1, 3), entity("copy", 1, 3));
        assertEquals("🙂林*周*", process(detector, USER, PART));
        assertEquals(2, events.stream().filter(e -> e.eventType() == SecurityEvent.Type.DATA_MASKED).count());
        assertTrue(events.stream().allMatch(e -> e.masking().detectionSource() == DetectionSource.FIELD_RULE));
    }

    @Test void duplicateSpanCannotConcealConflictingEntityId() {
        var detector = spans(entity("first", 1, 3), entity("alias", 1, 3), entity("alias", 3, 5));
        assertTrue(HIDDEN.equals(process(detector, USER, PART)), "同一实体编号出现在不同区间");
    }

    @Test void changesInLengthDoNotMoveLaterEntities() {
        var rule = new MaskingPolicy("project", true, 1, List.of(PROJECT), List.of(CONFIDENTIAL),
                List.of("read"), List.of(VIEW), false, REPLACE, "project");
        var detector = spans(new SensitiveEntity("b", "x", PROJECT, 3, 5, DetectionSource.FIELD_RULE),
                new SensitiveEntity("a", "x", PROJECT, 1, 3, DetectionSource.FIELD_RULE));
        assertEquals("🙂[科研项目][科研项目]", process(detector, USER, rule));
    }

    @Test void noPolicyAndExplicitDenialHideTheEntireFreeText() {
        var detector = spans(entity("a", 1, 3));
        assertEquals(HIDDEN, process(detector, USER));
        assertEquals(HIDDEN, process(detector, USER, PART, policy("deny", 90, HIDE, "hide")));
    }

    @Test void completeDetectionAndFullPermissionCannotRelaxStrictCoverage() {
        var snapshot = new MaskingPolicySnapshot(1, true, HIDE, Map.of(), Map.of("/", List.of("/notes")),
                List.of(policy("full", 1, KEEP, "keep")));
        var result = spans(new SensitiveEntity("e", "x", PERSON, 1, 3, DetectionSource.NER));
        var processor = new PolicyBasedFieldProcessor(() -> snapshot, (id, r, p) -> USER, result, events::add);
        assertEquals(HIDDEN, resolve(processor, "demo", ITEM));
        assertFalse(events.toString().contains("林禾"));
    }

    @Test void regexBatchAndAuditContainNoText() {
        var rules = List.of(new MaskingPolicy("mobile", true, 10, List.of(PHONE), List.of(CONFIDENTIAL),
                        List.of("read"), List.of(VIEW), false, PARTIAL, "phone"),
                new MaskingPolicy("mail", true, 10, List.of(EMAIL), List.of(CONFIDENTIAL), List.of(),
                        List.of(VIEW), false, PARTIAL, "email"));
        var processor = new PolicyBasedFieldProcessor(() -> snapshot(1, rules.toArray(MaskingPolicy[]::new)),
                (id, r, p) -> USER, new RuleSensitiveDetector(), events::add);
        var text = new TextCandidate("i", "/notes", "notes", "🙂13800000000，student@example.com，13800000000");
        assertEquals("🙂138****0000，s***@example.com，138****0000", resolve(processor, "demo", text));
        assertEquals(6, events.size());
        for (var value : List.of("13800000000", "138****0000", "example.com", "🙂", "/notes")) {
            assertFalse(events.toString().contains(value));
        }
        assertTrue(events.stream().allMatch(event -> event.masking().detectionSource() == DetectionSource.REGEX));
    }

    @ParameterizedTest
    @ValueSource(strings = {"negative", "past", "zero", "reversed", "overlap", "wrong", "unknown", "same-id"})
    void invalidOrAmbiguousSpansHideTheWholeField(String mode) {
        var second = switch (mode) {
            case "negative" -> entity("b", -1, 1);
            case "past" -> entity("b", 3, 6);
            case "zero" -> entity("b", 3, 3);
            case "reversed" -> entity("b", 4, 3);
            case "overlap" -> entity("b", 2, 4);
            case "wrong" -> new SensitiveEntity("b", "wrong", PERSON, 3, 5, DetectionSource.FIELD_RULE);
            case "unknown" -> new SensitiveEntity("b", "x", SensitiveType.UNKNOWN, 3, 5, DetectionSource.FIELD_RULE);
            default -> entity("a", 3, 5);
        };
        assertEquals(HIDDEN, process(spans(entity("a", 1, 3), second), USER, PART));
        assertEquals(SecurityEvent.Type.MASKING_FAILED, events.getFirst().eventType());
    }

    @Test void noEntitiesIncompleteDetectionAndExceptionAreDifferentFromRelease() {
        assertEquals(HIDDEN, process(spans(), USER, PART));
        assertEquals(SecurityEvent.Type.DATA_MASKED, events.getLast().eventType());
        assertEquals(HIDDEN, process((item, type) -> SensitiveDetector.Result.INCOMPLETE, USER, PART));
        assertEquals(SecurityEvent.Type.MASKING_FAILED, events.getLast().eventType());
        assertEquals(HIDDEN, process((item, type) -> { throw new IllegalStateException("林禾"); }, USER, PART));
        assertEquals(SecurityEvent.Type.MASKING_FAILED, events.getLast().eventType());
        assertFalse(events.toString().contains("林禾"));
    }

    @Test void declaredFieldRequiresCompleteCoverageEvenWithFullPermissions() {
        var snap = new MaskingPolicySnapshot(1, true, HIDE, Map.of("/", Map.of("/notes", PERSON)), Map.of(),
                List.of(policy("full", 1, KEEP, "keep")));
        for (var detector : List.of(spans(), spans(entity("a", 1, 3)))) {
            assertEquals(HIDDEN, resolve(new PolicyBasedFieldProcessor(() -> snap, (id, r, p) -> USER,
                    detector, events::add), "demo", ITEM));
        }
    }

    @Test void accessGatesAreIndependent() {
        var detector = spans(entity("a", 1, 3));
        var keep = policy("full", 1, KEEP, "keep");
        var denied = assertThrows(CompletionException.class, () -> process(detector, access(false, true, true), keep));
        assertInstanceOf(PolicyBasedFieldProcessor.RecordDenied.class, denied.getCause());
        assertEquals(HIDDEN, process(detector, access(true, false, true), keep));
        assertEquals("🙂林*周明", process(detector, access(true, true, false), keep, PART));
        assertEquals(ITEM.originalText(), process(detector, USER, keep, PART));
    }

    @Test void priorityAndExplicitDenialAndTie() {
        var engine = new MaskingPolicyEngine();
        var entity = entity("a", 1, 3);
        var permit = policy("full", 1, KEEP, "keep");
        assertEquals(KEEP, engine.decide(snapshot(1, PART, permit), entity, INTERNAL, USER).action());
        assertEquals(HIDE, engine.decide(snapshot(2, PART, permit, policy("deny", 90, HIDE, "hide")),
                entity, INTERNAL, USER).action());
        assertEquals("CONFLICT", engine.decide(snapshot(3, PART, policy("tie", 20, KEEP, "keep")),
                entity, INTERNAL, USER).reasonCode());
        assertEquals(HIDE, engine.decide(snapshot(4, permit), entity, SensitivityLevel.UNKNOWN, USER).action());
        assertEquals(HIDE, engine.decide(snapshot(5), entity, INTERNAL, USER).action());
    }

    @Test void businessPublicationIsIndependentOfPermissions() {
        var classifier = new SensitivityClassifier();
        var published = new AccessContext(true, "r", "p", false, true, VIEW, Set.of(), true, true, false);
        assertEquals(PUBLIC, classifier.classify(PROJECT, published));
        assertEquals(CONFIDENTIAL, classifier.classify(PROJECT, USER));
        assertEquals(RESTRICTED, classifier.classify(ID_CARD, published));
    }

    @Test void singleBatchHoldsOneSnapshotAcrossUpdate() {
        var current = new AtomicReference<>(snapshot(1, PART));
        var processor = new PolicyBasedFieldProcessor(current::get, (id, r, p) -> {
            current.set(snapshot(2, policy("hide", 10, HIDE, "hide")));
            return USER;
        }, (item, type) -> new SensitiveDetector.Result(SensitiveDetector.Status.COMPLETE, List.of(new SensitiveEntity("e", item.itemId(),
                PERSON, 0, 2, DetectionSource.FIELD_RULE))), events::add);
        var items = List.of(new TextCandidate("a", "/notes", "notes", "林禾"), new TextCandidate("b", "/notes", "notes", "周明"));
        var first = processor.process("demo", items).join();
        assertEquals(List.of("林*", "周*"), FieldResults.resolve(items, first, FieldResults.FailureMode.ERROR));
        assertTrue(events.stream().allMatch(e -> e.policyVersion() == 1));
        assertEquals(HIDDEN, resolve(processor, "next", items.getFirst()));
        assertEquals(2, events.getLast().policyVersion());
    }

    @Test void concurrentCallersHaveIsolatedPermissions() throws Exception {
        var snapshot = snapshot(1, PART, policy("full", 1, KEEP, "keep"));
        var processor = new PolicyBasedFieldProcessor(() -> snapshot, (id, r, p) -> access(true, true, id.startsWith("full")),
                spans(entity("a", 1, 3)), events::add);
        try (var pool = Executors.newFixedThreadPool(6)) {
            var results = new ArrayList<Future<String>>();
            for (int i = 0; i < 60; i++) {
                String request = (i % 2 == 0 ? "full" : "part") + i;
                results.add(pool.submit(() -> resolve(processor, request, ITEM)));
            }
            for (int i = 0; i < results.size(); i++) {
                assertEquals(i % 2 == 0 ? ITEM.originalText() : "🙂林*周明", results.get(i).get(3, TimeUnit.SECONDS));
            }
        }
    }

    @Test void auditFailureCannotUndoMasking() {
        var processor = new PolicyBasedFieldProcessor(() -> snapshot(1, PART), (id, r, p) -> USER,
                spans(entity("a", 1, 3)), event -> { throw new IllegalStateException(); });
        assertEquals("🙂林*周明", resolve(processor, "demo", ITEM));
        assertEquals(2, processor.publicationFailures());
    }

    @Test void detectorFailureIsDistinctFromIncompleteAndCompletedEmpty() {
        SensitiveDetector broken = (item, type) -> { throw new IllegalStateException(); };
        var input = List.of(new SensitiveDetector.Input(ITEM, null));
        assertEquals(SensitiveDetector.Status.FAILED, broken.detectBatch(input).get("x").status());
        assertEquals(SensitiveDetector.Status.COMPLETE, spans().detectBatch(input).get("x").status());
        assertEquals(SensitiveDetector.Status.INCOMPLETE, SensitiveDetector.Result.INCOMPLETE.status());
    }

    @Test void batchExcludesDeniedFieldsAndRejectsWrongResponseIds() {
        var sent = new ArrayList<String>();
        var detector = new SensitiveDetector() {
            public Result detect(TextCandidate item, SensitiveType type) { throw new AssertionError(); }
            public Map<String, Result> detectBatch(List<Input> inputs) {
                inputs.forEach(i -> sent.add(i.item().itemId()));
                return Map.of("unexpected", new Result(Status.COMPLETE, List.of()));
            }
        };
        var snapshot = new MaskingPolicySnapshot(1, true, HIDE, Map.of(), Map.of("/", List.of("/notes", "/restricted")),
                List.of(PART));
        var processor = new PolicyBasedFieldProcessor(() -> snapshot, (id, route, p) -> access(true, p.equals("/notes"), true),
                detector, events::add);
        var items = List.of(ITEM, new TextCandidate("y", "/restricted", "restricted", "合成数据"));
        var results = processor.process("batch", items).join();
        assertEquals(List.of("x"), sent);
        assertEquals(List.of(HIDDEN, HIDDEN), FieldResults.resolve(items, results, FieldResults.FailureMode.ERROR));
        assertEquals(SecurityEvent.Type.MASKING_FAILED, events.getLast().eventType());
    }
}
