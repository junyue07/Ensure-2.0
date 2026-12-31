package com.ensure.proxy.auth;

import com.ensure.proxy.config.RemoteConfig;
import com.ensure.proxy.context.*;
import com.ensure.proxy.exception.ProxyFailure;
import com.ensure.proxy.filter.RequestFilter;
import io.netty.handler.codec.http.HttpHeaders;
import reactor.core.publisher.Mono;
import java.util.List;
import static com.ensure.proxy.exception.ProxyFailure.Error.*;

/** 只规范化凭据和路由，认证由客户执行。未登记的路径不能作为明文旁路。 */
public record CustomerSessionFilter(RemoteConfig config) implements RequestFilter {
    @Override public Mono<ProxyResponse> filter(ProxyExchange exchange, byte[] body) {
        String path=exchange.rawUri.split("[?]",2)[0];
        boolean protectedRoute=config.routes().containsKey(path);
        if (!protectedRoute && !config.publicPaths().contains(path)) throw new ProxyFailure(NOT_FOUND);
        if (protectedRoute && (!exchange.method.equals("GET") || body.length!=0)) throw new ProxyFailure(METHOD);
        sanitize(exchange.requestHeaders,protectedRoute);
        return Mono.empty();
    }

    public void sanitize(HttpHeaders h,boolean required) {
        if (h.contains("Authorization") || h.contains("Proxy-Authorization")) throw new ProxyFailure(CUSTOMER_AUTH);
        for (var name:List.of("X-Upstream-Key","X-Role","X-Roles","X-User-Id","X-Permissions","X-Published",
                "X-Project-Member","X-Resource-Binding","X-Forwarded-User","X-Project-Id")) h.remove(name);
        String session=null;
        for (String line:h.getAll("Cookie")) {
            for (String pair:line.split(";")) {
                String[] parts=pair.strip().split("=",2);
                if (!parts[0].strip().equalsIgnoreCase(config.cookie())) continue;
                if (session!=null || parts.length!=2 || !parts[0].equals(config.cookie())
                        || !parts[1].matches("[a-zA-Z0-9_-]{16,128}")) throw new ProxyFailure(CUSTOMER_AUTH);
                session=parts[0]+"="+parts[1];
            }
        }
        h.remove("Cookie");
        if (session!=null) h.set("Cookie",session);
        else if (required) throw new ProxyFailure(CUSTOMER_AUTH);
    }
}
