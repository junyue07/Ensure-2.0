package com.ensure.proxy;

import com.ensure.contracts.*;
import com.ensure.engine.FieldProcessor;
import com.ensure.engine.masking.*;
import com.ensure.proxy.ai.AiDispatcher;
import com.ensure.proxy.auth.PasswordHash;
import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import reactor.netty.DisposableServer;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.*;

import static com.ensure.proxy.AiDemo.*;
import static com.ensure.proxy.AuthDemo.*;
import static org.junit.jupiter.api.Assertions.*;

abstract class AuthHttpSupport {
    static final String LOGIN = "/auth/login";
    static final String EXPORT = "/api/research/export";
    static final String SHARE = "/api/research/share";
    static final String STUDENT = "/api/student";
    static final String ME = "/auth/me";
    static final String LOGOUT = "/auth/logout";
    static final String ROW = "/data/1/description";
    static final Path CONFIG = Path.of("../config");
    final String password = UUID.randomUUID().toString();
    final AtomicInteger forwarded = new AtomicInteger();
    final AtomicReference<String> body = new AtomicReference<>(DATA);
    final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    @TempDir Path temp;
    ProxyApplication app;
    DisposableServer origin;
    AuthConfig auth;
    List<AuthConfig.Account> accounts;

    @BeforeEach void setup() throws Exception {
        var c = AuthConfig.file(CONFIG.resolve("auth.example.json"),AuthConfig.class);
        auth = new AuthConfig(temp.resolve("accounts.json").toString(),c.sessionSeconds(),c.maxSessions(),
                c.loginsPerMinute(),c.permissions(),c.routes(),c.projects());
        var users = AuthConfig.file(CONFIG.resolve("accounts.example.json"),AuthDemo.Template.class);
        accounts = new ArrayList<>();
        for (var entry : users.users()) {
            accounts.add(new AuthConfig.Account(entry.userId(),entry.username(),PasswordHash.create(password.toCharArray()),
                    entry.enabled(), entry.roles()));
        }
        save();
        origin = upstream(0, body::get, forwarded::incrementAndGet);
    }

    void save() throws Exception {
        JSON.writeValue(Path.of(auth.accountsPath()).toFile(),new AuthConfig.Accounts(accounts));
    }

    void start(AiDispatcher.Backend backend) throws Exception {
        var config = new ProxyConfig(HOST,0,HOST,origin.port(),1000,5000,65536,65536,
                new RuleFileConfig(CONFIG.resolve("rules.json"),false,3000),1024,
                TestConfigFiles.demoResponse("proxy-auth.example.properties"),
                CONFIG.resolve("masking-auth.example.json"),TestConfigFiles.ai("ai-tuned.example.json"),auth);
        app = new ProxyApplication(config, FieldProcessor.hideAll(), AuthorizationContextProvider.DENY, backend);
    }

    @AfterEach void stop() {
        client.close();
        try {
            if (app != null) {
                app.close();
                assertTrue(app.aiStats().released());
                assertFalse(app.aiStats().closeTimeout());
                assertEquals(0,app.auditStats().failed());
            }
        } finally {
            if (origin != null) origin.disposeNow();
        }
    }

    HttpRequest.Builder request(String path, String token) {
        var req = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + app.port() + path))
                .timeout(Duration.ofSeconds(8));
        return token == null ? req : req.header("Authorization","Bearer " + token);
    }

    JsonNode send(HttpRequest.Builder req, int status) throws Exception {
        var r = client.send(req.build(), HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(status, r.statusCode());
        assertEquals("private, no-store", r.headers().firstValue("Cache-Control").orElseThrow());
        return JSON.readTree(r.body());
    }

    JsonNode get(String path, String token, int status) throws Exception {
        return send(request(path, token), status);
    }

    JsonNode post(String name, String secret, int status) throws Exception {
        return send(request(LOGIN,null).header("Content-Type","application/json").POST(
                HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(Map.of(
                        "username",name, "password",secret)))), status);
    }

    String login(String name) throws Exception {
        var result = post(name,password,200);
        assertEquals("Bearer",result.path("tokenType").asText());
        assertEquals(auth.sessionSeconds(),result.path("expiresIn").intValue());
        String token = result.path("accessToken").asText();
        assertTrue(token.matches("[A-Za-z0-9_-]{43}"));
        return token;
    }

    void logout(String token) throws Exception {
        send(request(LOGOUT,token).POST(HttpRequest.BodyPublishers.noBody()),200);
        get(PROJECTS,token,401);
    }
}
