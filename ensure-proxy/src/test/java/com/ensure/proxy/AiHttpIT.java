package com.ensure.proxy;

import com.ensure.contracts.AccessScene;
import com.ensure.contracts.ProjectContext.State;
import com.ensure.engine.masking.AccessContext;
import com.ensure.engine.masking.SensitiveDetector.Status;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static com.ensure.proxy.AiDemo.*;
import static org.junit.jupiter.api.Assertions.*;

/** -Pmodels 使用冻结权重，通过真实回环 HTTP 核对客户端最终收到的 JSON。 */
class AiHttpIT extends AiHttpSupport {
    @Test void realModelAndRuleFusion() throws Exception {
        start(real(), null);
        var student = get("student");
        assertEquals("20********56", student.get("studentId").asText());
        assertEquals("s***@example.com", student.get("email").asText());
        assertEquals(0, app.aiStats().requests());
        assertEquals("项目联络员林*已提交材料。", get("person").get("description").asText());
        assertEquals("李**就职于[科研机构]。", get("organization").get("abstract").asText());
        assertEquals("🧭[科研项目]已于上周向社会公开。", get("research").get("description").asText());
        assertEquals("𠀀字展区的讲解员林*介绍了[科研项目]。", get("unicode").get("description").asText());
        assertEquals("林*参与尚未公开的[科研项目]，联系邮箱为s***@example.com。", get("mixed").get("content").asText());
        assertEquals("[科研项目]去年已公开，[科研项目]今年再次展出。", get("repeat").get("description").asText());
        assertEquals("[科研项目]已于上周向社会公开，而[科研项目]尚未公开。", get("dual").get("content").asText());
        assertEquals(HIDDEN, get("normal").get("remark").asText());
        var before = app.aiStats();
        var array = get("projects");
        assertEquals(4, array.size());
        for (var row : array) {
            assertTrue(row.get("active").booleanValue());
            assertTrue(row.get("description").asText().contains("[科研项目]"));
        }
        var after = app.aiStats();
        assertEquals(1, after.batches() - before.batches());
        assertEquals(4, after.texts() - before.texts());
        for (var state : State.values()) {
            assertEquals(1L, after.disclosures().getOrDefault(state,0L) - before.disclosures().getOrDefault(state,0L));
        }
        assertEquals(1, after.emptyTexts());
        assertEquals(0, after.fallbacks());
        assertEquals(HIDDEN, get("long").get("content").asText());
        for (var row : get("many")) assertEquals(HIDDEN, row.get("description").asText());
        assertEquals(1, app.aiStats().outcomes().get(Status.TOO_LONG));
        assertEquals(2, app.aiStats().exceeded());
        assertTrue(app.auditStats().succeeded() > 0);
    }

    @Test void recordAccessPrecedesModelAndSurvivesPolicyChanges() throws Exception {
        start(real(), null);
        identity = (id, route, p) -> AccessContext.ANONYMOUS;
        send("/demo/projects",403);
        assertEquals(0, app.aiStats().requests());
        var full = new AccessContext(true, "synthetic", "", false, false, AccessScene.VIEW,
                Set.of("education.full"), true,true,true);
        var hidden = new AccessContext(true,"synthetic", "",false,false, AccessScene.VIEW,
                Set.of(),true,false,false);
        // 服务端为本次模拟响应绑定各指针的访问属性，不接受客户端身份声明。
        var grants = Map.of("/data/0/description",full, "/data/1/description",hidden);
        identity = (id, route, path) -> grants.getOrDefault(path,READER);
        var array = get("projects");
        assertEquals(3, app.aiStats().texts());
        assertEquals("星河计划已于上周向社会公开。", array.at("/0/description").asText());
        assertEquals(HIDDEN,array.at("/1/description").asText());
        assertTrue(array.at("/2/description").asText().contains("[科研项目]"));
        policy.put("freeTextMode","STRICT");
        reload(2);
        await(() -> app.maskingStatus().version() == 2);
        for (var row : get("projects")) assertEquals(HIDDEN,row.get("description").asText());
        ((ObjectNode)policy.get("sources")).remove("/demo/research");
        reload(3);
        await(() -> app.maskingStatus().failures() == 1);
        assertEquals(2, app.maskingStatus().version());
        assertEquals(HIDDEN,get("research").get("description").asText());
    }
}
