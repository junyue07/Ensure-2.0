package com.ensure.proxy.auth;

import com.ensure.contracts.*;
import com.ensure.engine.masking.*;
import com.ensure.proxy.config.AuthConfig;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** 只从当前已解析的可信响应取资源 ID，不向推理层传递身份、权限或项目成员表。 */
public final class RecordAuthorization {
    private RecordAuthorization() {}

    public static AuthorizationContextProvider bind(AuthConfig config, RequestIdentity user, String route, JsonNode root) {
        var resource = config.routes().get(route);
        if (user == null || resource == null || !user.has("education.read")) return AuthorizationContextProvider.DENY;
        var scene = resource.scene();
        boolean admin = user.has("education.full");
        var data = root.path("data");
        if (resource.kind() == AuthConfig.Kind.STUDENT) {
            var context = new AccessContext(true, "student-info", "", false, false, scene, user.permissions(),
                    true, true, admin && scene == AccessScene.VIEW);
            return (id, path, pointer) -> context;
        }
        if (!data.isArray()) return AuthorizationContextProvider.DENY;
        var seen = new HashSet<String>();
        var fields = new HashMap<String, AccessContext>();
        for (int i = 0; i < data.size(); i++) {
            String projectId = data.get(i).path("projectId").textValue();
            if (projectId == null || !seen.add(projectId)) return AuthorizationContextProvider.DENY;
            var project = config.projects().get(projectId);
            if (project == null) return AuthorizationContextProvider.DENY;
            boolean member = project.members().contains(user.userId());
            boolean canKeep = scene == AccessScene.VIEW
                    && (admin || project.published() || member && user.has("project.read"));
            // 下标只用于把本次查到的授权还原到对应 JSON Pointer。
            fields.put("/data/" + i + "/description", new AccessContext(true, projectId, projectId, member,
                    project.published(), scene, user.permissions(), true, true, canKeep));
        }
        var empty = new AccessContext(true, "projects", "", false, false, scene, user.permissions(),
                true, false, false);
        return (id, path, pointer) -> fields.isEmpty() && pointer.isEmpty() ? empty
                : fields.getOrDefault(pointer, AccessContext.ANONYMOUS);
    }
}
