package com.ensure.proxy;

import com.ensure.contracts.TextCandidate;
import com.ensure.engine.masking.SensitiveDetector;
import com.ensure.proxy.ai.*;
import com.ensure.proxy.config.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class SitesTest {
    @TempDir Path temp;

    private Sites.Site site(String id,String... domains) {
        return new Sites.Site(id,"测试",true,List.of(domains),temp.resolve(id+".properties").toString(),
                "","","","","");
    }

    @Test void readsExampleAndRejectsUnknownKeys() throws Exception {
        var file=Path.of("../config/sites.example.json");
        var config=Sites.load(file);
        assertEquals(List.of("education","research"),config.sites().stream().map(Sites.Site::siteId).toList());
        var malformed=Files.writeString(temp.resolve("bad.json"),Files.readString(file).replace("domains","domain"));
        assertThrows(java.io.IOException.class,()->Sites.load(malformed));
    }

    @Test void exactHostAndSni() {
        assertEquals("a.test",Sites.resolve(List.of("A.TEST.:443"),true,"a.test"));
        assertThrows(IllegalArgumentException.class,()->Sites.resolve(List.of("a.test"),true,"b.test"));
        assertThrows(IllegalArgumentException.class,()->Sites.resolve(List.of("a.test"),true,null));
        assertThrows(IllegalArgumentException.class,()->Sites.resolve(List.of(),false,null));
        assertThrows(IllegalArgumentException.class,()->Sites.resolve(List.of("a.test","a.test"),false,null));
    }

    @ParameterizedTest @ValueSource(strings={"", "a..test","a.test..","a-.test","*.test","a.test:0","a.test:65536",
            "a.test:","a.test:1:2","a.test,other.test","a.test/","a test","中文.test","a.test@b.test","127.0.0.1"})
    void rejectsInvalidHost(String input) {
        assertThrows(IllegalArgumentException.class,()->Sites.host(input));
    }

    @Test void invalidConfigurations() {
        var a=site("a","A.test","alias.test");
        for (var b:List.of(site("b","alias.test."),site("a","b.test"),site("b","x.test","X.test")))
            assertThrows(IllegalArgumentException.class,()->new Sites(1,"127.0.0.1",1234,0,false,List.of(a,b)));
        assertThrows(IllegalArgumentException.class,()->new Sites(1,"0.0.0.0",1234,0,false,List.of(a)));
        assertThrows(IllegalArgumentException.class,()->new Sites(1,"127.0.0.1",0,1234,false,List.of(a)));
    }

    @Test void sharedBackendClosesAfterLastLease() throws Exception {
        var closes=new AtomicInteger();
        var owner=new SharedModel(new AiDispatcher.Backend(){
            public List<SensitiveDetector.Result> infer(List<TextCandidate> items) { return List.of(); }
            public void close() { closes.incrementAndGet(); }
        });
        var a=owner.acquire();
        var b=owner.acquire();
        owner.close();
        a.close();
        a.close();
        assertEquals(0,closes.get());
        assertTrue(b.infer(List.of()).isEmpty());
        assertThrows(IllegalStateException.class,owner::acquire);
        b.close();
        owner.close();
        assertEquals(1,closes.get());
    }

    private String send(int port,String domain) throws Exception {
        try (var socket=new Socket("127.0.0.1",port)) {
            socket.setSoTimeout(4000);
            socket.getOutputStream().write(("GET / HTTP/1.1\r\nHost: "+domain+
                    "\r\nX-Forwarded-Host: other.test\r\nConnection: close\r\n\r\n").getBytes());
            return new String(socket.getInputStream().readAllBytes());
        }
    }

    @Test void aliasRoutingUnknownHostAndShutdown() throws Exception {
        var origin=HttpServer.create().host("127.0.0.1").port(0).handle((req,res)->
                res.sendString(Mono.just(req.requestHeaders().get("Host")+" "+req.requestHeaders().contains("X-Forwarded-Host"))))
                .bindNow();
        try {
            var a=site("a","main.test","alias.test");
            Files.writeString(Path.of(a.properties()),Files.readString(Path.of("../config/proxy-education.example.properties"))
                    .replace("19093",String.valueOf(origin.port())).replace("config/rules-security.example.json","../config/rules.json"));
            int port;
            try (var socket=new ServerSocket(0)) { port=socket.getLocalPort(); }
            try (var server=new MultiSiteServer(new Sites(1,"127.0.0.1",port,0,false,List.of(a)))) {
                assertTrue(send(port,"ALIAS.test.:8080").contains("127.0.0.1:"+origin.port()+" false"));
                assertTrue(send(port,"other.test").startsWith("HTTP/1.1 421"));
                assertEquals(1,server.stats("a").requests());
                assertEquals(1,server.stats("a").forwarded());
            }
            try (var portCheck=new ServerSocket(port,1,InetAddress.getByName("127.0.0.1"))) {
                assertEquals(port,portCheck.getLocalPort());
            }
        } finally { origin.disposeNow(); }
    }
}
