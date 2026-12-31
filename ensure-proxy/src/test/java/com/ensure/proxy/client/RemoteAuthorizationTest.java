package com.ensure.proxy.client;

import com.ensure.proxy.auth.*;
import com.ensure.proxy.config.*;
import com.ensure.proxy.exception.ProxyFailure;
import com.fasterxml.jackson.databind.*;
import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.channel.ConnectTimeoutException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.netty.http.server.HttpServer;

import java.io.IOException;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;
import static org.junit.jupiter.api.Assertions.*;

class RemoteAuthorizationTest {
    @TempDir Path dir;
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String ROUTE="/api/catalog/projects";
    private static final String RID=UUID.randomUUID().toString();
    private static final String BIND="1:"+UUID.randomUUID();
    private static final String COOKIE="SCHOOL="+UUID.randomUUID();
    private static final String KEY=UUID.randomUUID()+"1234567";
    private static final String A="""
            {"resourceId":"A","canView":true,"canViewPlaintext":true,"member":true,"published":false}
            """;
    private static final String B=A.replace("\"A\"","\"B\"").replace("true,\"member\":true","false,\"member\":false");
    private static final String ANSWER="""
            {"requestId":"%s","binding":"%s","subject":{"userId":"1","roles":["USER"],
             "permissions":["education.read","project.read"]},"resources":[%s,%s]}
            """.formatted(RID,BIND,B,A);

    private ProxyConfig config(int port,String from,String to) throws Exception {
        String key=Files.writeString(dir.resolve("key"),"http://127.0.0.1:"+port+"\n"+KEY).toString().replace('\\','/');
        String json=Files.readString(Path.of("../config/auth-remote.example.json")).replace("19093",""+port)
                .replace("\"concurrency\": 8","\"concurrency\": 1");
        String remote=Files.writeString(dir.resolve("remote"),json).toString().replace('\\','/');
        String s=Files.readString(Path.of("../config/proxy-education-remote.example.properties"))
                .replace("19093",""+port).replace("config/auth-remote.example.json",remote)
                .replace("config/local/education/origin.key",key).replace("ai.path=config/ai-tuned.example.json","")
                .replace(from,to);
        return ProxyConfig.load(Files.writeString(dir.resolve("settings"),s).toString());
    }

    private static JsonNode rows(String... ids) {
        var root=JSON.createObjectNode();
        var a=root.putArray("data");
        for(String id:ids) {
            var row=a.addObject().put("description","synthetic");
            if (id!=null) row.put("projectId",id);
        }
        return root;
    }

    @Test void conflictingSettingsCannotStart() throws Exception {
        var config=config(19093,"!","!");
        assertNull(config.auth());
        assertNotNull(config.remote());
        for (String[] change:List.of(new String[]{"REMOTE","LOCAL"},new String[]{"REMOTE","anything"},
                new String[]{"auth.mode","auth.path=bad\nauth.mode"},new String[]{"upstream.credential-file","other"},
                new String[]{"upstream.port=19093","upstream.port=19094"},new String[]{ROUTE,"/wrong"})) {
            assertThrows(IllegalArgumentException.class,()->config(19093,change[0],change[1]));
        }
    }

    @Test void onlySessionSurvives() throws Exception {
        var filter=new CustomerSessionFilter(config(19093,"!","!").remote());
        var h=new DefaultHttpHeaders().set("Cookie","other=a; "+COOKIE).set("X-User-Id","5")
                .set("X-Role","ADMIN").set("X-Upstream-Key","invalid");
        filter.sanitize(h,true);
        assertEquals(1,h.size());
        assertEquals(COOKIE,h.get("Cookie"));
        assertThrows(ProxyFailure.class,()->filter.sanitize(h.copy().add("Cookie",COOKIE),true));
        assertThrows(ProxyFailure.class,()->filter.sanitize(h.copy().add("Authorization","bad"),true));
    }

    @Test void invalidAndMissingIds() throws Exception {
        var route=config(19093,"!","!").remote().routes().get(ROUTE);
        for(var root:List.of(rows("A","A"),rows("A",null),rows(" "),rows("1","2","3")))
            assertThrows(ProxyFailure.class,()->RemoteGrants.query(route,root,2));
    }

    @Test void reorderAndStrictMatching() throws Exception {
        var route=config(19093,"!","!").remote().routes().get(ROUTE);
        var query=RemoteGrants.query(route,rows("A","B"),2);
        var provider=RemoteGrants.bind(route,query,RID,BIND,JSON.readValue(ANSWER,RemoteGrants.Answer.class));
        assertTrue(provider.resolve(RID,ROUTE,"/data/0/description").fullAllowed());
        assertFalse(provider.resolve(RID,ROUTE,"/data/1/description").fullAllowed());
        assertFalse(provider.resolve("different",ROUTE,"/data/0/description").canReadRecord());
        for(String wrong:List.of(ANSWER.replace(B,A),ANSWER.replace(B+",",""),ANSWER.replace(A,A+","+B),
                ANSWER.replace("\"B\"","\"C\""),ANSWER.replace(RID,"other"),ANSWER.replace(BIND,"1:other"),
                ANSWER.replace("\"userId\":\"1\"","\"userId\":\"2\""),ANSWER.replace("\"canView\":true","\"canView\":false")))
            assertThrows(ProxyFailure.class,()->RemoteGrants.bind(route,query,RID,BIND,JSON.readValue(wrong,RemoteGrants.Answer.class)));
    }

    @Test void timeoutClassification() {
        assertEquals("GRANT_TIMEOUT",RemoteAuthorizationClient.transportError(new ConnectTimeoutException("timeout")).getMessage());
        assertEquals("GRANT_SERVICE",RemoteAuthorizationClient.transportError(new IOException()).getMessage());
    }

    @Test void transportFailuresAndRecovery() throws Exception {
        var body=new AtomicReference<>(ANSWER);
        var status=new AtomicInteger(200);
        var received=new AtomicInteger();
        var service=HttpServer.create().host("127.0.0.1").port(0).handle((req,res)->
                req.receive().aggregate().asString().flatMap(text->{
                    received.incrementAndGet();
                    if (!COOKIE.equals(req.requestHeaders().get("Cookie")) || !KEY.equals(req.requestHeaders().get("X-Upstream-Key"))
                            || !req.uri().equals("/internal/security/authorize") || text.contains("synthetic")
                            || req.requestHeaders().contains("Authorization")) return res.status(400).send().then();
                    if (status.get()==0) return Mono.<Void>never();
                    return res.status(status.get()).header("Connection","close").header("Content-Type","application/json")
                            .sendString(Mono.just(body.get())).then();
                })).bindNow();
        var workers=Schedulers.newBoundedElastic(2,8,"test-grant");
        try(var client=new RemoteAuthorizationClient(config(service.port(),"!","!"),workers)) {
            var action=client.authorize(RID,ROUTE,rows("A","B"),BIND,COOKIE);
            assertNotNull(action.block());
            for(var item:Map.of(401,"GRANT_AUTH",403,"GRANT_DENIED",500,"GRANT_SERVICE",302,"GRANT_SERVICE",0,"GRANT_TIMEOUT").entrySet()){
                status.set(item.getKey());
                assertEquals(item.getValue(),assertThrows(ProxyFailure.class,action::block).getMessage());
            }
            status.set(200);
            for(String value:List.of("{","x".repeat(17000),ANSWER.replace("subject","omitted"),
                    ANSWER.replace("\"userId\"","\"userId\":\"1\",\"userId\""),ANSWER.replace("\"member\":true","\"member\":\"true\""))){
                body.set(value);
                assertEquals("GRANT_INVALID",assertThrows(ProxyFailure.class,action::block).getMessage());
            }
            status.set(0);
            int expected=received.get()+1;
            var pending=action.subscribe();
            long until=System.nanoTime()+Duration.ofMillis(400).toNanos();
            while(received.get()<expected && System.nanoTime()<until) Thread.onSpinWait();
            assertEquals("GRANT_SERVICE",assertThrows(ProxyFailure.class,action::block).getMessage());
            pending.dispose();
            status.set(200);
            body.set(ANSWER);
            assertNotNull(action.block());
            assertEquals(2,client.stats().successes());
            assertEquals(5,client.stats().invalid());
            assertEquals(1,client.stats().timeouts());
            service.disposeNow();
            assertEquals("GRANT_SERVICE",assertThrows(ProxyFailure.class,action::block).getMessage());
        } finally {
            workers.dispose();
            service.disposeNow();
        }
    }
}
