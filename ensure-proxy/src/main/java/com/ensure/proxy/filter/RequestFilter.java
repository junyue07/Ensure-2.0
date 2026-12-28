package com.ensure.proxy.filter;

import com.ensure.proxy.context.ProxyExchange;
import com.ensure.proxy.context.ProxyResponse;
import reactor.core.publisher.Mono;

@FunctionalInterface
public interface RequestFilter {
    /** 返回空 Mono 继续执行，产生响应则短路，不再访问上游。正文只读。 */
    Mono<ProxyResponse> filter(ProxyExchange exchange, byte[] body);
}
