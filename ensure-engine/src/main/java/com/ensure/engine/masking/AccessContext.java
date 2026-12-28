package com.ensure.engine.masking;

import com.ensure.contracts.AccessScene;
import java.util.Objects;
import java.util.Set;

/** 授权方为当前记录的当前字段提供属性。资源标识和成员关系不能由客户端声明。 */
public record AccessContext(boolean trusted, String resourceId, String projectId, boolean member,
                            boolean published, AccessScene scene, Set<String> permissions,
                            boolean recordAllowed, boolean fieldAllowed, boolean fullAllowed) {
    public static final AccessContext ANONYMOUS = new AccessContext(false, "", "", false, false,
            AccessScene.VIEW, Set.of(), false, false, false);

    public AccessContext {
        Objects.requireNonNull(scene);
        permissions = Set.copyOf(permissions);
    }

    public boolean canReadRecord() {
        return trusted && resourceId != null && !resourceId.isBlank() && recordAllowed;
    }

    public boolean projectMember() {
        return trusted && member && projectId != null && !projectId.isBlank();
    }

    @Override public String toString() { return "AccessContext[trusted=" + trusted + "]"; }
}
