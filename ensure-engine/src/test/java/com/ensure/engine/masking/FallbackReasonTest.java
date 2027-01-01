package com.ensure.engine.masking;

import com.ensure.contracts.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class FallbackReasonTest {
    @Test void syntheticSuffixFailsPersonStrategyButOrdinaryHideAndEmptyAreNotFailures() {
        var policy = new MaskingPolicy("person",true,1,List.of(SensitiveType.PERSON),
                List.of(SensitivityLevel.INTERNAL),List.of(),List.of(AccessScene.VIEW),false,MaskAction.PARTIAL,"person");
        var snapshot = new MaskingPolicySnapshot(1,true,MaskAction.HIDE,
                Map.of("/",Map.of("/name",SensitiveType.PERSON,"/phone",SensitiveType.PHONE)),
                Map.of("/",List.of("/text")),List.of(policy),MaskingPolicySnapshot.FreeTextMode.ENTITY_ONLY);
        var access = new AccessContext(true,"demo","",false,false,AccessScene.VIEW,Set.of(),true,true,false);
        var engine = new PolicyBasedFieldProcessor(()->snapshot,(id,r,p)->access,new RuleSensitiveDetector(),e->{});
        var output = engine.process("demo",List.of(new TextCandidate("a","/name","name","示例生2"),
                new TextCandidate("b","/name","name","林禾"),new TextCandidate("c","/phone","phone","14000000001"),
                new TextCandidate("d","/text","text","今日会议"))).join();
        assertEquals(List.of(true,false,false,false),output.stream().map(FieldProcessingResult::fallback).toList());
        assertEquals(List.of(MaskAction.HIDE,MaskAction.PARTIAL,MaskAction.HIDE,MaskAction.HIDE),
                output.stream().map(FieldProcessingResult::action).toList());
    }
}
