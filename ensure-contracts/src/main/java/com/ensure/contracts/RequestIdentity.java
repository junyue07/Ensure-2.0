package com.ensure.contracts;

import java.util.Set;

/** 仅在成功验证服务端会话后构建。没有凭证或可变的当前用户状态。 */
public record RequestIdentity(String userId, String username, Set<String> roles, Set<String> permissions) {
    public RequestIdentity {
        roles = Set.copyOf(roles);
        permissions = Set.copyOf(permissions);
    }

    public boolean authenticated() { return true; }
    public boolean has(String permission) { return permissions.contains(permission); }
    @Override public String toString() { return "RequestIdentity[authenticated]"; }
}
