package com.ensure.proxy;

import com.ensure.contracts.*;
import com.ensure.engine.FieldResults;
import com.ensure.engine.masking.*;
import com.ensure.proxy.ai.AiDispatcher;
import com.ensure.proxy.config.LabChannel.*;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 单次识别、两组固定虚构资格。无业务会话、远程授权、发布或审计依赖。 */
final class LabAnalysis {
    record Branch(Scenario scenario, boolean published, boolean member, boolean fieldAllowed, AccessScene scene,
                  MaskAction action, String reason, String output, List<PolicyBasedFieldProcessor.Trace> traces) {
        @Override public String toString() { return "LabBranch"; }
    }
    record Result(String site, long version, String model, Mode mode, String status, String offsets,
                  List<SensitiveEntity> rules, List<SensitiveEntity> predictions, List<Branch> branches, long elapsedMs,long modelMs) {}

    private static AccessContext fixture(Scenario scenario) {
        boolean member = scenario == Scenario.MEMBER;
        boolean denied = scenario == Scenario.DENIED;
        return new AccessContext(true, "fixture", "project", member, scenario == Scenario.PUBLIC || denied,
                scenario == Scenario.EXPORT ? AccessScene.EXPORT : AccessScene.VIEW,
                member ? Set.of("education.read","project.read") : denied ? Set.of() : Set.of("education.read"),
                true, !denied, !denied);
    }

    static Result analyze(Input in, MaskingPolicySnapshot snapshot, String model, AiDispatcher.Backend backend,
                          BooleanSupplier expired) {
        long start = System.nanoTime();
        if (!in.valid() || !snapshot.enabled() || !snapshot.textPaths().getOrDefault(in.route(),List.of()).contains(in.path()))
            throw new IllegalArgumentException("FIELD");
        var mode = in.mode() == Mode.CONFIGURED ? Mode.valueOf(snapshot.source(in.route(),in.path()).name()) : in.mode();
        String name = in.path().substring(in.path().lastIndexOf('/')+1).replace("~1","/").replace("~0","~");
        var item = new TextCandidate("input",in.path(),name,in.text());
        var detector = new RuleSensitiveDetector();
        var rules = mode == Mode.MODEL_ONLY ? null : detector.detect(item,null);
        long before = System.nanoTime();
        var prediction = mode == Mode.RULE_ONLY ? null : backend.infer(List.of(item),expired).getFirst();
        long modelMs = prediction==null ? -1 : (System.nanoTime()-before)/1_000_000;
        if (expired.getAsBoolean()) throw new IllegalArgumentException("TIMEOUT");
        if (prediction != null && !prediction.complete()) throw new IllegalArgumentException(prediction.status().name());
        if (rules != null && !rules.complete()) throw new IllegalArgumentException(rules.status().name());
        List<SensitiveEntity> patterns = rules == null ? List.of() : rules.entities();
        List<SensitiveEntity> entities = prediction == null ? List.of() : prediction.entities();
        if (patterns.size() + entities.size() > 64) throw new IllegalArgumentException("LIMIT_EXCEEDED");
        var processor = new PolicyBasedFieldProcessor(()->snapshot,AuthorizationContextProvider.DENY,detector,e->{});
        var branches = new ArrayList<Branch>();
        String status = patterns.isEmpty() && entities.isEmpty() ? "EMPTY" : "COMPLETE";
        for (Scenario scenario : List.of(in.first(),in.second())) {
            var access = fixture(scenario);
            var preview = processor.preview(snapshot,item,access,rules,prediction);
            var field = preview.field();
            if (field.fallback()) status = "FALLBACK";
            var output = switch (field.processingStatus()) {
                case KEEP -> in.text();
                case REPLACE -> field.processedText();
                default -> FieldResults.HIDDEN;
            };
            branches.add(new Branch(scenario,access.published(),access.projectMember(),access.fieldAllowed(),
                    access.scene(),field.action(),preview.reason(),output,preview.traces()));
        }
        return new Result(in.site(),snapshot.version(),prediction == null ? null : model,mode,status,
                "Unicode code points [start,end)",patterns,entities,branches,(System.nanoTime()-start)/1_000_000,modelMs);
    }
}
