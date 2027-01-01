package com.ensure.proxy;

import com.ensure.contracts.*;
import com.ensure.engine.masking.*;
import com.ensure.proxy.ai.AiDispatcher;
import com.ensure.proxy.config.LabChannel.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static com.ensure.contracts.SensitivityLevel.CONFIDENTIAL;
import static com.ensure.contracts.ProjectContext.State.*;
import static com.ensure.proxy.config.LabChannel.Scenario.*;
import static org.junit.jupiter.api.Assertions.*;

class LabAnalysisTest {
    MaskingPolicy policy(String id, boolean member, List<SensitivityLevel> levels, int order, MaskAction action) {
        return new MaskingPolicy(id,true,order,List.of(SensitiveType.PROJECT),levels,
                List.of(member?"project.read":"education.read"),List.of(AccessScene.VIEW),member,
                action,action==MaskAction.KEEP?"keep":"project");
    }
    MaskingPolicySnapshot snapshot = new MaskingPolicySnapshot(3,true,MaskAction.HIDE,Map.of(),
            Map.of("/p",List.of("/text")),List.of(
            policy("member",true,List.of(CONFIDENTIAL),1,MaskAction.KEEP),
            policy("view",false,List.of(SensitivityLevel.PUBLIC),2,MaskAction.KEEP),
            policy("other",false,List.of(CONFIDENTIAL),3,MaskAction.REPLACE)),
            MaskingPolicySnapshot.FreeTextMode.ENTITY_ONLY,Map.of("/p",Map.of("/text",MaskingPolicySnapshot.Source.HYBRID)));
    AtomicInteger calls = new AtomicInteger();

    SensitiveEntity project(int start, boolean visible) {
        return new SensitiveEntity("e"+start,"input",SensitiveType.PROJECT,start,start+2,DetectionSource.NER,
                new ProjectContext(visible?DISCLOSED:PLANNED,Map.of(DISCLOSED,visible?1.:0.,
                        UNDISCLOSED,0.,PLANNED,visible?0.:1.,UNKNOWN,0.)));
    }
    AiDispatcher.Backend backend(SensitiveEntity... entities) {
        return items -> {
            calls.incrementAndGet();
            return List.of(new SensitiveDetector.Result(SensitiveDetector.Status.COMPLETE,List.of(entities)));
        };
    }
    Input input(Scenario a, Scenario b, Mode mode) {
        return new Input("site",3,"/p","/text","🧭星河 星河",mode,a,b);
    }
    @Test void oneInferenceTwoConditionsAndOffsets() {
        var result=LabAnalysis.analyze(input(Scenario.PUBLIC,PRIVATE,Mode.CONFIGURED),snapshot,"v",backend(project(1,true)),()->false);
        assertEquals(1,calls.get());
        assertEquals("🧭星河 星河",result.branches().getFirst().output());
        assertEquals("🧭[科研项目] 星河",result.branches().getLast().output());
        assertEquals("NOT_PUBLIC",result.branches().getLast().traces().getFirst().basis());
    }
    @Test void predictionCanOnlyRestrict() {
        var b=LabAnalysis.analyze(input(Scenario.PUBLIC,MEMBER,Mode.HYBRID),snapshot,"v",backend(project(1,false)),()->false).branches();
        assertEquals("MODEL_RESTRICTED",b.getFirst().traces().getFirst().basis());
        assertEquals("MEMBER",b.getLast().traces().getFirst().basis());
    }
    @Test void multipleGrantsAreNotPropagated() {
        var result=LabAnalysis.analyze(input(MEMBER,DENIED,Mode.MODEL_ONLY),snapshot,"v",
                backend(project(1,false),project(4,true)),()->false);
        assertEquals("AMBIGUOUS_PROJECT",result.branches().getFirst().traces().getFirst().basis());
        assertTrue(result.branches().stream().allMatch(b->b.action()==MaskAction.HIDE));
        assertEquals("DENIED",result.branches().getLast().reason());
    }
    @Test void noPredictionsOnTimeoutOrInvalidInput() {
        var in=input(MEMBER,EXPORT,Mode.HYBRID);
        assertEquals("TIMEOUT",assertThrows(IllegalArgumentException.class,
                ()->LabAnalysis.analyze(in,snapshot,"v",backend(),()->true)).getMessage());
        assertFalse(new Input("site",1,"/p","/x","林".repeat(700),Mode.HYBRID,MEMBER,PRIVATE).valid());
        assertThrows(IllegalArgumentException.class,()->LabAnalysis.analyze(
                new Input("site",3,"/p","/missing","x",Mode.HYBRID,MEMBER,PRIVATE),snapshot,"v",backend(),()->false));
        assertEquals(1,calls.get());
    }
    @Test void rulesOnlySkipsModelAndEmptyTriggersProtection() {
        var result=LabAnalysis.analyze(input(MEMBER,EXPORT,Mode.RULE_ONLY),snapshot,"v",backend(),()->false);
        assertEquals("EMPTY",result.status());
        assertEquals(0,calls.get());
        assertNull(result.model());
        assertTrue(result.branches().stream().allMatch(b->b.action()==MaskAction.HIDE));
    }
}
