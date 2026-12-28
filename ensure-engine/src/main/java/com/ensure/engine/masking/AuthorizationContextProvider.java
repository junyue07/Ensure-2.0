package com.ensure.engine.masking;

@FunctionalInterface
public interface AuthorizationContextProvider {
    /** 按代理生成的请求 ID、配置路由及含数组下标的指针查找可信业务属性。 */
    AccessContext resolve(String requestId, String route, String fieldPath);

    AuthorizationContextProvider DENY = (id, route, path) -> AccessContext.ANONYMOUS;
}
