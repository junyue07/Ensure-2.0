package com.ensure.proxy.filter;

import com.ensure.proxy.context.ProxyExchange;
import com.ensure.proxy.context.ProxyResponse;
import reactor.core.publisher.Mono;

@FunctionalInterface
public interface ResponseFilter {
    /** 必须产生一个最终或中间响应。需要改写时使用 withBody，不原地修改数组。 */
    Mono<ProxyResponse> filter(ProxyExchange exchange, ProxyResponse response);
}
