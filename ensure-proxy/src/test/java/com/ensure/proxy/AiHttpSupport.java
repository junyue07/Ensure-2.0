package com.ensure.proxy;

import com.ensure.engine.FieldProcessor;
import com.ensure.engine.masking.*;
import com.ensure.proxy.ai.AiDispatcher;
import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import reactor.netty.DisposableServer;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static com.ensure.proxy.AiDemo.*;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

abstract class AiHttpSupport {
    @TempDir Path temp;
    Path rules, mask;
    ObjectNode policy;
    DisposableServer origin;
    ProxyApplication app;
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    volatile AuthorizationContextProvider identity = (id, route, path) -> READER;

    @BeforeEach void setup() throws Exception {
        rules = Files.copy(Path.of("../config/rules.json"), temp.resolve("rules.json"));
        mask = Files.copy(Path.of("../config/masking-ai.example.json"), temp.resolve("mask.json"));
        policy = (ObjectNode) JSON.readTree(mask.toFile());
        origin = upstream(0);
    }

    @AfterEach void cleanup() {
        try {
            if (app != null) {
                app.close();
                app.close();
                if (app.aiStats() != null) {
                    assertTrue(app.aiStats().released());
                    assertFalse(app.aiStats().closeTimeout());
                    assertEquals(0, app.aiStats().active() + app.aiStats().queued());
                }
            }
        } finally {
            origin.disposeNow();
            client.close();
        }
    }

    void start(AiConfig config, AiDispatcher.Backend backend) throws Exception {
        app = new ProxyApplication(local(origin.port(),rules,mask,config), FieldProcessor.hideAll(),
                (id, route, pointer) -> identity.resolve(id, route, pointer), backend);
    }

    void reload(int version) throws Exception {
        policy.put("version", version);
        TestConfigFiles.replace(Files.writeString(temp.resolve("next.json"), policy.toString()), mask);
    }

    static void await(BooleanSupplier condition) {
        long start = System.nanoTime();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - start > SECONDS.toNanos(3)) fail("等待异步状态超时");
            java.util.concurrent.locks.LockSupport.parkNanos(MILLISECONDS.toNanos(5));
        }
    }

    HttpRequest request(String path) {
        return HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + app.port() + path))
                .timeout(Duration.ofSeconds(5)).header("X-Role","admin").header("X-Project-Member","true").build();
    }

    HttpResponse<byte[]> send(String path, int status) throws Exception {
        var response = client.send(request(path), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(status, response.statusCode());
        assertEquals(response.body().length, response.headers().firstValueAsLong("Content-Length").orElseThrow());
        return response;
    }

    JsonNode get(String route) throws Exception {
        var r = send("/demo/" + route, 200);
        var headers = r.headers();
        assertTrue(headers.firstValue("Content-Type").orElseThrow().contains("UTF-8"));
        assertEquals("private, no-store", headers.firstValue("Cache-Control").orElseThrow());
        for (String k : new String[]{"Digest", "ETag", "Transfer-Encoding"}) assertTrue(headers.firstValue(k).isEmpty());
        var data = JSON.readTree(r.body()).get("data");
        if (data.has("note")) {
            assertEquals("保留原值",data.get("note").asText());
            assertEquals(1,data.get("count").intValue());
        }
        return data;
    }
}
