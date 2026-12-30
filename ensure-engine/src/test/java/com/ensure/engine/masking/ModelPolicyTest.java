package com.ensure.engine.masking;

import com.ensure.contracts.*;
import com.ensure.engine.FieldResults;
import com.ensure.engine.masking.MaskingPolicySnapshot.*;
import com.ensure.engine.masking.SensitiveDetector.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static com.ensure.contracts.MaskAction.*;
import static com.ensure.contracts.ProjectContext.State;
import static com.ensure.contracts.SensitiveType.*;
import static com.ensure.contracts.SensitivityLevel.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static org.junit.jupiter.api.Assertions.*;

class ModelPolicyTest {
    private static final String PATH = "/description";
    private static final TextCandidate ITEM = new TextCandidate("id",PATH,"description","星河计划已公开。");
    private static final AccessContext FULL = new AccessContext(true,"resource","",false,true, AccessScene.VIEW,
            Set.of("view"),true,true,true);
    private static final List<TextCandidate> ITEMS = List.of(ITEM);

    private static MaskingPolicy policy(SensitivityLevel level, MaskAction action) {
        return new MaskingPolicy("policy-" + level,true,1,List.of(PROJECT),List.of(level),List.of("view"),
                List.of(AccessScene.VIEW),false, action, action == KEEP ? "keep" : "project");
    }

    private static MaskingPolicySnapshot snapshot(long version, FreeTextMode mode) {
        return new MaskingPolicySnapshot(version,true,HIDE,Map.of(),Map.of("/",List.of(PATH)),
                List.of(policy(PUBLIC,KEEP),policy(CONFIDENTIAL,REPLACE)),mode,
                Map.of("/",Map.of(PATH,Source.HYBRID)));
    }

    private static SensitiveEntity project(State state) {
        var scores = new EnumMap<State,Double>(State.class);
        for (var label : State.values()) scores.put(label,label == state ? 0.7 : 0.1);
        return new SensitiveEntity("id:ner:0","id",PROJECT,0,4,DetectionSource.NER,new ProjectContext(state,scores));
    }

    private static Map<String,Result> prediction(State state) {
        return Map.of("id",new Result(Status.COMPLETE,List.of(project(state))));
    }

    private static String resolve(List<FieldProcessingResult> results) {
        return FieldResults.resolve(ITEMS,results,FieldResults.FailureMode.ERROR).getFirst();
    }

    @ParameterizedTest @EnumSource(State.class)
    void semanticStateCanOnlyRestrictTrustedBusinessPublication(State state) {
        var events = new ArrayList<SecurityEvent>();
        var role = new AtomicReference<>(FULL);
        var processor = new PolicyBasedFieldProcessor(() -> snapshot(1,FreeTextMode.ENTITY_ONLY),
                (id,r,p) -> role.get(), new RuleSensitiveDetector(),events::add,
                items -> CompletableFuture.completedFuture(prediction(state)));
        assertEquals(state == State.DISCLOSED ? ITEM.originalText() : "[科研项目]已公开。",
                resolve(processor.process("req",ITEMS).join()));
        assertEquals(state,events.getFirst().masking().disclosure());
        assertFalse(events.toString().contains("星河"));
        role.set(new AccessContext(true,"resource","",false,false,AccessScene.VIEW,Set.of("view"),true,true,true));
        assertEquals("[科研项目]已公开。",resolve(processor.process("req",ITEMS).join()));
        role.set(new AccessContext(true,"resource","",false,true,AccessScene.VIEW,Set.of("view"),true,true,false));
        assertEquals(HIDDEN,resolve(processor.process("req",ITEMS).join()));
    }

    @Test void publicViewNeedsPriorityAndCannotOverrideDenial() {
        var view = policy(PUBLIC, KEEP);
        var replace = new MaskingPolicy("mask", true, 5, List.of(PROJECT), List.of(PUBLIC), List.of("view"),
                List.of(AccessScene.VIEW), false, REPLACE, "project");
        var conflict = new MaskingPolicy("tie", true, 1, List.of(PROJECT), List.of(PUBLIC), List.of("view"),
                List.of(AccessScene.VIEW), false, REPLACE, "project");
        var deny = new MaskingPolicy("deny", true, 100, List.of(PROJECT), List.of(PUBLIC), List.of(),
                List.of(AccessScene.VIEW), false, HIDE, "hide");
        var engine = new MaskingPolicyEngine();
        java.util.function.Function<List<MaskingPolicy>, MaskDecision> decide = rules -> engine.decide(
                new MaskingPolicySnapshot(1,true,HIDE,Map.of(),Map.of("/",List.of(PATH)),rules),
                project(State.DISCLOSED), PUBLIC, FULL);
        assertEquals(KEEP, decide.apply(List.of(replace, view)).action());
        assertEquals(HIDE, decide.apply(List.of(view, conflict)).action());
        assertEquals(HIDE, decide.apply(List.of(view, replace, deny)).action());
    }

    @Test void oneProjectGrantCannotKeepTwoMentionsEvenWhenBothPredictPublic() {
        var text = new TextCandidate("id",PATH,"description","星河计划与云帆工程。");
        var first = project(State.DISCLOSED);
        var second = new SensitiveEntity("id:ner:1","id",PROJECT,5,9,DetectionSource.NER,first.project());
        var role = new AtomicReference<>(FULL);
        var member = new MaskingPolicy("member",true,0,List.of(PROJECT),List.of(CONFIDENTIAL),
                List.of("view"),List.of(AccessScene.VIEW),true,KEEP,"keep");
        var policies = new MaskingPolicySnapshot(1,true,HIDE,Map.of(),Map.of("/",List.of(PATH)),
                List.of(member,policy(PUBLIC,KEEP),policy(CONFIDENTIAL,REPLACE)),FreeTextMode.ENTITY_ONLY,
                Map.of("/",Map.of(PATH,Source.MODEL_ONLY)));
        var processor = new PolicyBasedFieldProcessor(() -> policies,(id,r,p) -> role.get(),
                new RuleSensitiveDetector(), event -> {}, items -> CompletableFuture.completedFuture(
                        Map.of("id", new Result(Status.COMPLETE,List.of(first,second)))));
        assertEquals(ProcessingStatus.HIDE, processor.process("one",List.of(text)).join().getFirst().processingStatus());
        role.set(new AccessContext(true,"record","star",true,false,AccessScene.VIEW,Set.of("view"),true,true,true));
        assertEquals(ProcessingStatus.HIDE, processor.process("two",List.of(text)).join().getFirst().processingStatus());
    }

    @Test void sameSpanRetainsRestrictionsAndConflictsHideWholeText() {
        var rules = new AtomicReference<SensitiveEntity>();
        var processor = new PolicyBasedFieldProcessor(() -> snapshot(1,FreeTextMode.ENTITY_ONLY),
                (id,r,p) -> FULL, (t,d) -> new Result(Status.COMPLETE,List.of(rules.get())), event -> {},
                items -> CompletableFuture.completedFuture(prediction(State.UNKNOWN)));
        rules.set(new SensitiveEntity("id:0","id",PROJECT,0,4,DetectionSource.REGEX));
        assertEquals("[科研项目]已公开。",resolve(processor.process("req",ITEMS).join()));
        for (var other : List.of(new SensitiveEntity("a","id",PERSON,0,4,DetectionSource.REGEX),
                new SensitiveEntity("a","id",PROJECT,1,3,DetectionSource.REGEX),
                new SensitiveEntity("a","id",PROJECT,2,6,DetectionSource.REGEX),
                new SensitiveEntity("a","id",PROJECT,0,6,DetectionSource.REGEX),
                project(State.DISCLOSED))) {
            rules.set(other);
            assertEquals(HIDDEN,resolve(processor.process("req",ITEMS).join()));
        }
    }

    @Test void asynchronousCompletionUsesOneSnapshotAndAuditFailureIsIsolated() {
        var snapshot = new AtomicReference<>(snapshot(1,FreeTextMode.STRICT));
        var pending = new CompletableFuture<Map<String,Result>>();
        var processor = new PolicyBasedFieldProcessor(snapshot::get,(id,r,p) -> FULL,new RuleSensitiveDetector(),
                event -> {throw new IllegalStateException();},items -> pending);
        var result = processor.process("one",ITEMS);
        snapshot.set(snapshot(2,FreeTextMode.ENTITY_ONLY));
        pending.complete(prediction(State.DISCLOSED));
        assertEquals(HIDDEN,resolve(result.join()));
        assertEquals(ITEM.originalText(),resolve(processor.process("two",ITEMS).join()));
        assertTrue(processor.publicationFailures() > 0);
    }
}
