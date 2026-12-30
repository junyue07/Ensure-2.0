package com.ensure.proxy;

import org.junit.jupiter.api.Test;
import java.util.*;
import static com.ensure.proxy.AuthDemo.*;
import static com.ensure.proxy.AiDemo.JSON;
import static com.ensure.engine.FieldResults.HIDDEN;
import static org.junit.jupiter.api.Assertions.*;

class AuthHttpIT extends AuthHttpSupport {
    @Test void identicalUpstreamAndRealModelForAllFiveUsers() throws Exception {
        start(null);
        get(PROJECTS,null,401);
        assertEquals(0,forwarded.get());
        var source = JSON.readTree(DATA).get("data");
        var visible = List.of(Set.of("P001"), Set.of("P001"), Set.of("P001","P002"), Set.of("P001","P003"),
                Set.of("P001","P002","P003","P004"));
        for (int index = 0; index < accounts.size(); index++) {
            var name = accounts.get(index).username();
            String token = login(name);
            var me = get(ME,token,200);
            assertEquals(name,me.get("username").asText());
            assertEquals(Set.of("userId","username","roles","permissions"),me.properties().stream()
                    .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet()));
            var rows = get(PROJECTS,token,200).get("data");
            assertEquals(4, rows.size());
            for (int i=0; i<4; i++) {
                var id = source.get(i).get("projectId").asText();
                assertEquals(id,rows.get(i).get("projectId").asText());
                var text = rows.get(i).get("description");
                if (visible.get(index).contains(id)) assertEquals(source.get(i).get("description"),text);
                else assertTrue(text.asText().contains("[科研项目]"));
            }
            var student = get(STUDENT,token,200).get("data");
            boolean admin = name.equals("admin01");
            assertEquals(admin ? "202300123456" : "20********56",student.get("studentId").asText());
            assertEquals(admin ? "student@example.com" : "s***@example.com",student.get("email").asText());
            for (String route : List.of(EXPORT,SHARE)) {
                var result = get(route,token,admin ? 200 : 403);
                if (admin) for (var row : result.get("data")) assertEquals(HIDDEN,row.get("description").asText());
            }
            logout(token);
        }
        assertEquals(12,forwarded.get());
        assertEquals(7,app.aiStats().successes());
        assertEquals(0,app.aiStats().fallbacks());
    }
}
