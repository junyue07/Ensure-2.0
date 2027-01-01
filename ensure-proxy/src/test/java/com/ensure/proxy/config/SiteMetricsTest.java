package com.ensure.proxy.config;

import com.ensure.proxy.context.ProxyExchange;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpMethod;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.netty.http.server.HttpServerRequest;

import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class SiteMetricsTest {
    @Test void deliveredFieldsAndFinalDecisionOnly(@TempDir Path dir) throws Exception {
        var request=(HttpServerRequest) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{HttpServerRequest.class},(proxy,method,args)->switch(method.getName()){
                    case "uri" -> "/path?synthetic=value";
                    case "method" -> HttpMethod.GET;
                    case "requestHeaders" -> new DefaultHttpHeaders();
                    default -> null;
                });
        var exchange=new ProxyExchange(request,"local");
        var metrics=new SiteMetrics(dir.toString(),"single",UUID.randomUUID().toString());
        metrics.start();
        exchange.outcome=ProxyExchange.Outcome.ALERT;
        exchange.partial=2;
        exchange.hidden=1;
        metrics.record(exchange,true);
        exchange.outcome=ProxyExchange.Outcome.BLOCK;
        metrics.record(exchange,false);
        metrics.flush();
        metrics.flush();
        try(var files=Files.list(dir.resolve("single/minutes"))) {
            long requests=0,alerts=0,blocks=0,fields=0,masked=0;
            for(var path:files.toList()){
                assertFalse(Files.readString(path).contains("synthetic"));
                var m=AuthConfig.decode(Files.readAllBytes(path),Minute.class);
                requests+=m.requests();
                alerts+=m.alerts();
                blocks+=m.blocked();
                fields+=m.partial()+m.hidden();
                masked+=m.masked();
            }
            assertEquals(2,requests);
            assertEquals(1,alerts);
            assertEquals(1,blocks);
            assertEquals(3,fields);
            assertEquals(1,masked);
        }
    }
}
