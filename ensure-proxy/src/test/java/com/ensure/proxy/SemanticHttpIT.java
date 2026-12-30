package com.ensure.proxy;

import com.ensure.contracts.ProjectContext.State;
import com.ensure.engine.FieldProcessor;
import com.ensure.proxy.ai.OnnxBackend;
import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static com.ensure.contracts.ProjectContext.State.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static com.ensure.proxy.AiDemo.*;
import static org.junit.jupiter.api.Assertions.*;

/** 只观察真实 ONNX 的状态，全部原始结果交回现有过滤链。 */
class SemanticHttpIT extends AiHttpSupport {
    private final AtomicReference<List<State>> states = new AtomicReference<>();
    private static final String PUBLIC_TEXT = "星河计划已于上周向社会公开。";
    private static final String MASKED = "[科研项目]已于上周向社会公开。";
    private static final String PLAN = "[科研项目]定于下周首次向公众公开。";
    private static final String QUESTION = "项目《[科研项目]》是否公开？暂未获得答复！";

    private List<String> descriptions(String path, State... expected) throws Exception {
        states.set(null);
        var array = get(path);
        assertEquals(List.of(expected), states.get());
        var descriptions = new ArrayList<String>();
        for (JsonNode row : array) {
            assertTrue(row.get("active").asBoolean());
            assertEquals(2, row.size());
            descriptions.add(row.get("description").textValue());
        }
        return descriptions;
    }

    @Test void realModelCannotGrantAccessAcrossRecordsOrThroughHeaders() throws Exception {
        origin.disposeNow();
        origin = upstream(0, SemanticDemo.BODIES);
        var ai = TestConfigFiles.ai("ai-tuned.example.json");
        var config = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 5000, 1024, 65536,
                new RuleFileConfig(rules, false, 3000), 1024,
                TestConfigFiles.demoResponse("proxy-semantic.example.properties"),
                Path.of("../config/masking-semantic.example.json"), ai);
        try (var backend = new OnnxBackend(ai)) {
            app = new ProxyApplication(config, FieldProcessor.hideAll(), SemanticDemo::resolve, items -> {
                var result = backend.infer(items);
                states.set(result.stream().flatMap(r -> r.entities().stream()).filter(e -> e.project() != null)
                        .map(e -> e.project().state()).toList());
                return result;
            });
            try (var application = app) {
                var four = new State[]{DISCLOSED, UNDISCLOSED, PLANNED, UNKNOWN};
                assertEquals(List.of(PUBLIC_TEXT, "项目[科研项目]尚未公开。", PLAN, QUESTION),
                        descriptions("semantic", four));
                assertEquals(1L, backend.timings().get("nerCalls"));
                assertEquals(1L, backend.timings().get("contextCalls"));
                assertEquals(4L, backend.timings().get("nerTokensCalls"));
                assertEquals(4L, backend.timings().get("contextTokensCalls"));
                assertEquals(List.of(MASKED), descriptions("semantic-restricted?published=true", DISCLOSED));
                assertEquals(List.of(HIDDEN), descriptions("semantic-denied?permission=education.read", DISCLOSED));
                assertEquals(List.of(PUBLIC_TEXT, "项目云帆工程尚未公开。", PLAN, QUESTION),
                        descriptions("semantic-member", four));
                for (String path : List.of("semantic-export", "semantic-share")) {
                    assertEquals(Collections.nCopies(4, HIDDEN), descriptions(path, four));
                }
                assertEquals(List.of(PUBLIC_TEXT, "[科研项目]是否公开，暂时无法确认。"),
                        descriptions("semantic-same", DISCLOSED, UNKNOWN));
                assertEquals("[科研项目]已于上周向社会公开，而[科研项目]尚未公开。", get("dual").get("content").asText());
                assertEquals(List.of(PLANNED, UNDISCLOSED), states.get());
                assertEquals(0, application.aiStats().fallbacks());
            }
        }
    }
}
