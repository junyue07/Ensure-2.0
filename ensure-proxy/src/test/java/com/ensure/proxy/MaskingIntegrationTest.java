package com.ensure.proxy;

import com.ensure.contracts.AccessScene;
import com.ensure.engine.FieldResults;
import com.ensure.engine.masking.AccessContext;
import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.IOException;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static com.ensure.contracts.AccessScene.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static java.util.concurrent.TimeUnit.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
class MaskingIntegrationTest {
    private static final String HOST = "127.0.0.1";
    private static final JsonMapper JSON = new JsonMapper();
    private static final String NAME = "/data/student/name";
    private static final String ID = "/data/student/studentId";
    private static final String FIRST = "/data/projects/0/name";
    private static final String SECOND = "/data/projects/1/name";
    private static final String PROJECT = "[科研项目]";
    private static final Path SAMPLE = Path.of("../config/masking-policies.json");
    private static final Path RULES = Path.of("../config/rules.json");

    @TempDir Path temp;
    private Path path;
    private DisposableServer origin;
    private ProxyConfig config;
    private ProxyApplication app;
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach void setup() throws Exception {
        path = Files.copy(SAMPLE, temp.resolve("mask.json"));
        byte[] body = Files.readAllBytes(Path.of("src/test/resources/education.json"));
        origin = HttpServer.create().host(HOST).port(0).handle((req, res) -> res.header("Content-Type", "application/json")
                .sendByteArray(Mono.just(body))).bindNow();
        var example = ProxyConfig.load("../config/proxy-masking.example.properties");
        assertEquals(Path.of("config/masking-policies.json").toAbsolutePath(), example.maskingPath());
        config = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 5000, 1024, 2048,
                new RuleFileConfig(RULES, true, 30), 256, example.responsePolicy(), path);
    }

    @AfterEach void cleanup() {
        try {
            if (app != null) app.close();
        } finally {
            origin.disposeNow();
            client.close();
        }
    }

    /** 授权只由测试端选择，项目成员只属于第一条记录。 */
    private enum Persona { ORDINARY, MEMBER, FULL, DOWNLOAD, SHARE, ADMIN }

    private static AccessContext mock(Persona persona, String pointer) {
        boolean first = pointer.startsWith("/data/projects/0/");
        boolean member = first && persona == Persona.MEMBER;
        boolean full = persona == Persona.FULL || persona == Persona.DOWNLOAD || persona == Persona.SHARE;
        var permissions = switch (persona) {
            case ORDINARY -> Set.of("education.read");
            case ADMIN -> Set.of("waf.admin");
            case MEMBER -> Set.of("education.read", "project.read");
            default -> Set.of("education.read", "education.full");
        };
        AccessScene scene = persona == Persona.DOWNLOAD ? EXPORT : persona == Persona.SHARE ? EXTERNAL_SHARE : VIEW;
        String project = first ? "alpha" : pointer.startsWith("/data/projects/1/") ? "beta" : "";
        return new AccessContext(true, "record-" + project, project, member, false, scene, permissions,
                true, true, full || persona == Persona.MEMBER);
    }

    private JsonNode get(int status) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + app.port() + "/education"))
                .header("X-Role", "admin").header("X-Project-Member", "true")
                .header("Authorization", "Bearer synthetic-only").timeout(Duration.ofSeconds(6)).build();
        var reply = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, reply.statusCode());
        assertEquals("private, no-store", reply.headers().firstValue("Cache-Control").orElseThrow());
        var root = JSON.readTree(reply.body());
        if (status == 200) {
            assertTrue(root.at("/data/count").isIntegralNumber());
            assertEquals(2, root.at("/data/count").intValue());
            assertTrue(root.at("/data/active").isBoolean());
            assertTrue(root.at("/data/remark").isNull());
            assertTrue(root.at("/data/projects").isArray());
            assertEquals(HIDDEN, root.at("/data/projects/0/description").textValue());
        } else {
            assertFalse(root.has("data"));
            assertTrue(root.has("requestId"));
            assertFalse(reply.body().contains("林禾") || reply.body().contains("星河计划"));
        }
        return root;
    }

    @Test void sameResponseChangesWithServerSideIdentityAndScene() throws Exception {
        var who = new AtomicReference<>(Persona.ORDINARY);
        app = ProxyApplication.withAuthorization(config, (id, route, pointer) -> mock(who.get(), pointer));
        var ordinary = get(200);
        assertEquals("林*", ordinary.at(NAME).textValue());
        assertEquals("20********56", ordinary.at(ID).textValue());
        assertEquals("s***@example.com", ordinary.at("/data/student/email").textValue());
        assertEquals(PROJECT, ordinary.at(FIRST).textValue());
        assertEquals(PROJECT, ordinary.at(SECOND).textValue());

        who.set(Persona.MEMBER);
        var member = get(200);
        assertEquals("星河计划", member.at(FIRST).textValue());
        assertEquals(PROJECT, member.at(SECOND).textValue());
        assertEquals("林*", member.at(NAME).textValue());

        who.set(Persona.FULL);
        var full = get(200);
        assertEquals("林禾", full.at(NAME).textValue());
        assertEquals("202300123456", full.at(ID).textValue());
        assertEquals("晨曦计划", full.at(SECOND).textValue());
        assertEquals("student@example.com", full.at("/data/student/email").textValue());
        for (var persona : List.of(Persona.DOWNLOAD, Persona.SHARE, Persona.ADMIN)) {
            who.set(persona);
            var protectedReply = get(200);
            for (var pointer : config.responsePolicy().routes().get("/education")) {
                assertEquals(HIDDEN, protectedReply.at(pointer).textValue());
            }
        }
        app.close();
        assertTrue(app.auditStats().succeeded() > 0);
        assertEquals(0, app.auditStats().failed() + app.auditStats().dropped());
    }

    @Test void productionDefaultsDenyDespiteRoleHeaders() throws Exception {
        app = new ProxyApplication(config);
        assertEquals("BLOCKED", get(403).get("code").asText());
    }

    @Test void recordDenialDoesNotLeakOtherColumns() throws Exception {
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> p.equals(SECOND)
                ? AccessContext.ANONYMOUS : mock(Persona.FULL, p));
        get(403);
    }

    @Test void authorizationFailureDoesNotExposeText() throws Exception {
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> { throw new IllegalStateException("林禾"); });
        get(403);
    }

    @Test void invalidFieldFormatIsHiddenEvenForFullView() throws Exception {
        replace(Files.readString(SAMPLE).replace("\"/data/student/studentId\": \"STUDENT_ID\"",
                "\"/data/student/studentId\": \"ID_CARD\""));
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> mock(Persona.FULL, p));
        assertEquals(HIDDEN, get(200).at(ID).textValue());
    }

    @Test void processingTimeoutDoesNotReturnOriginal() throws Exception {
        var gate = new CountDownLatch(1);
        var response = new ResponsePolicy(true, config.responsePolicy().routes(), 32, 500, 20, 256, 1024, 250,
                FieldResults.FailureMode.ERROR);
        var limited = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 5000, 1024, 2048, config.rules(), 64, response, path);
        app = ProxyApplication.withAuthorization(limited, (id, route, p) -> {
            // 仅在测试工作线程等待闩锁，模拟未及时提供业务属性。
            try {
                gate.await(3, SECONDS);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                return AccessContext.ANONYMOUS;
            }
            return mock(Persona.FULL, p);
        });
        try {
            assertEquals("TIMEOUT", get(504).get("code").textValue());
        } finally {
            gate.countDown();
        }
    }

    private void replace(String json) throws IOException {
        var candidate = Files.writeString(temp.resolve("next.json"), json);
        TestConfigFiles.replace(candidate, path);
    }

    private void await(BooleanSupplier condition) {
        long start = System.nanoTime();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() - start > SECONDS.toNanos(3)) fail("等待配置切换超时");
            java.util.concurrent.locks.LockSupport.parkNanos(MILLISECONDS.toNanos(5));
        }
    }

    @Test void atomicReloadVersionGuardAndFailureRecovery() throws Exception {
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> mock(Persona.ORDINARY, p));
        assertEquals("林*", get(200).at(NAME).textValue());
        String base = Files.readString(SAMPLE);
        String v2 = base.replace("\"version\": 1", "\"version\": 2")
                .replace("\"action\": \"PARTIAL\"", "\"action\": \"HIDE\"")
                .replaceAll("\"strategyId\": \"(person|student|phone|email|card)\"", "\"strategyId\": \"hide\"");
        replace(v2);
        await(() -> app.maskingStatus().version() == 2);
        assertEquals(HIDDEN, get(200).at(NAME).textValue());
        String v3 = base.replace("\"version\": 1", "\"version\": 3");
        for (String invalid : List.of(base, base.replace("\"version\": 1", "\"version\": 2"), "{",
                v3.replace("\"student\"", "\"not-registered\""))) {
            long failed = app.maskingStatus().failures();
            replace(invalid);
            await(() -> app.maskingStatus().failures() > failed);
            assertEquals(2, app.maskingStatus().version());
            assertEquals(HIDDEN, get(200).at(NAME).textValue());
        }
        replace(v3);
        await(() -> app.maskingStatus().version() == 3);
        assertEquals("林*", get(200).at(NAME).textValue());
        assertEquals(3, app.maskingStatus().successes());
    }

    @ParameterizedTest
    @ValueSource(strings = {"duplicate", "missing", "unknown", "action", "strategy", "mismatch", "type", "id", "path"})
    void invalidPolicyFailsStartup(String mode) throws Exception {
        var base = Files.readString(SAMPLE);
        replace(switch (mode) {
            case "duplicate" -> base.replace("\"version\": 1", "\"version\": 1, \"version\": 2");
            case "missing" -> base.replace("\"version\": 1,", "");
            case "unknown" -> base.replace("\"version\": 1", "\"version\": 1, \"x\": 1");
            case "action" -> base.replace("\"defaultAction\": \"HIDE\"", "\"defaultAction\": \"KEEP\"");
            case "strategy" -> base.replace("\"student\"", "\"unregistered\"");
            case "mismatch" -> base.replace("\"student\"", "\"phone\"");
            case "type" -> base.replace("\"STUDENT_ID\"", "\"NOT_A_TYPE\"");
            case "id" -> base.replace("member-project", "full-view");
            default -> base.replace("/data/student/name", "/wrong");
        });
        assertThrows(IOException.class, () -> new ProxyApplication(config));
    }
}
