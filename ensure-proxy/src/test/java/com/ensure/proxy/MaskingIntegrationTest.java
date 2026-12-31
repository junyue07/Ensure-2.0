package com.ensure.proxy;

import com.ensure.contracts.AccessScene;
import com.ensure.engine.FieldResults;
import com.ensure.engine.masking.AccessContext;
import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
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
    private final CompletableFuture<Void> upstreamGate=new CompletableFuture<>();
    private final CountDownLatch atOrigin=new CountDownLatch(1);
    private volatile boolean holdResponse;
    private ProxyConfig config;
    private ProxyApplication app;
    private ObjectNode fixture;
    private final Map<JsonNode, String> businessIds = new IdentityHashMap<>();
    private final Map<String, Map<String, String>> bindings = new ConcurrentHashMap<>();
    private static final String MIXED = "林禾参与尚未公开的星河计划，联系邮箱为student@example.com。";
    private static final String DESC = "/data/projects/0/description";
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();

    @BeforeEach void setup() throws Exception {
        path = Files.copy(SAMPLE, temp.resolve("mask.json"));
        fixture = (ObjectNode) JSON.readTree(Files.readAllBytes(Path.of("src/test/resources/education.json")));
        for (var project : fixture.at("/data/projects")) {
            businessIds.put(project, project.get("name").asText().equals("星河计划") ? "alpha" : "beta");
        }
        origin = HttpServer.create().host(HOST).port(0).handle((req, res) -> {
            // 模拟业务方在生成响应时绑定记录。下标仅定位本次响应，授权依据是服务端业务 ID。
            var refs = new HashMap<String, String>();
            var array = fixture.at("/data/projects");
            if (array.isArray()) {
                for (int i = 0; i < array.size(); i++) {
                    String project = businessIds.get(array.get(i));
                    if (project != null) refs.put("/data/projects/" + i, project);
                }
            }
            bindings.put(req.requestHeaders().get("X-Request-Id"), Map.copyOf(refs));
            atOrigin.countDown();
            var response=Mono.just(fixture.toString());
            return res.header("Content-Type", "application/json").sendString(
                    holdResponse ? Mono.fromFuture(upstreamGate).then(response) : response);
        }).bindNow();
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

    /** 授权只由测试端选择，项目成员只属于 alpha 项目。 */
    private enum Persona { ORDINARY, MEMBER, FULL, DOWNLOAD, SHARE, ADMIN }

    private String projectOf(String requestId, String pointer) {
        if (!pointer.startsWith("/data/projects/")) return "";
        return bindings.get(requestId).get(pointer.substring(0, pointer.lastIndexOf('/')));
    }

    private AccessContext mock(Persona persona, String requestId, String pointer) {
        String project = projectOf(requestId, pointer);
        if (project == null) return AccessContext.ANONYMOUS;
        boolean member = project.equals("alpha") && persona == Persona.MEMBER;
        boolean full = persona == Persona.FULL || persona == Persona.DOWNLOAD || persona == Persona.SHARE;
        var permissions = switch (persona) {
            case ORDINARY -> Set.of("education.read");
            case ADMIN -> Set.of("waf.admin");
            case MEMBER -> Set.of("education.read", "project.read");
            default -> Set.of("education.read", "education.full");
        };
        AccessScene scene = persona == Persona.DOWNLOAD ? EXPORT : persona == Persona.SHARE ? EXTERNAL_SHARE : VIEW;
        return new AccessContext(true, "record-" + project, project, member, false, scene, permissions,
                true, true, full || persona == Persona.MEMBER);
    }

    private JsonNode request(int status) throws Exception {
        var req = HttpRequest.newBuilder(URI.create("http://" + HOST + ":" + app.port() + "/education"))
                .header("X-Role", "admin").header("X-Project-Member", "true")
                .header("Authorization", "Bearer synthetic-only").timeout(Duration.ofSeconds(6)).build();
        var reply = client.send(req, HttpResponse.BodyHandlers.ofString());
        assertEquals(status, reply.statusCode());
        assertEquals("private, no-store", reply.headers().firstValue("Cache-Control").orElseThrow());
        var root = JSON.readTree(reply.body());
        if (status != 200) {
            assertFalse(root.has("data"));
            assertTrue(root.has("requestId"));
            assertFalse(reply.body().contains("星河") || reply.body().contains("林禾")
                    || reply.body().contains("example.com") || reply.body().contains("合成项目"));
        }
        return root;
    }

    private JsonNode get(int status) throws Exception {
        var root = request(status);
        if (status == 200) {
            assertTrue(root.at("/data/count").isIntegralNumber());
            assertEquals(2, root.at("/data/count").intValue());
            assertTrue(root.at("/data/active").isBoolean());
            assertTrue(root.at("/data/remark").isNull());
            assertTrue(root.at("/data/projects").isArray());
            assertEquals(HIDDEN, root.at("/data/projects/0/description").textValue());
        }
        return root;
    }

    private ArrayNode projects(int count) {
        var records = (ArrayNode) fixture.at("/data/projects");
        records.removeAll();
        for (int i = 0; i < count; i++) {
            var row = records.addObject().put("name", "合成项目" + i).put("description", "内部说明");
            businessIds.put(row, UUID.randomUUID().toString());
        }
        ((ObjectNode) fixture.get("data")).put("count", count);
        return records;
    }

    private void ordinary() throws IOException {
        app = ProxyApplication.withAuthorization(config, (id, route, pointer) -> mock(Persona.ORDINARY, id, pointer));
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 12})
    void everyActualProjectIsProtected(int count) throws Exception {
        projects(count);
        var paths = new CopyOnWriteArrayList<String>();
        app = ProxyApplication.withAuthorization(config, (id, route, pointer) -> {
            paths.add(pointer);
            return mock(Persona.ORDINARY, id, pointer);
        });
        var root = request(200);
        assertEquals(count, root.at("/data/projects").size());
        assertEquals("林*", root.at(NAME).textValue());
        for (int i = 0; i < count; i++) {
            String prefix = "/data/projects/" + i;
            assertTrue(PROJECT.equals(root.at(prefix + "/name").textValue()), "项目名称未保护");
            assertEquals(HIDDEN, root.at(prefix + "/description").textValue());
            assertTrue(paths.contains(prefix + "/name") && paths.contains(prefix + "/description"));
        }
        assertEquals(3 + 2 * count, paths.size());
        assertEquals(paths.size(), new HashSet<>(paths).size());
    }

    @Test void strictByDefaultNeverExposesContextOfRecognizedEmail() throws Exception {
        ((ObjectNode) fixture.at("/data/projects/0")).put("description", MIXED);
        var file = (ObjectNode) JSON.readTree(Files.readString(path));
        file.remove("freeTextMode");
        replace(file.toString());
        ordinary();
        var reply = request(200);
        assertFalse(reply.at(DESC).textValue().contains("星河计划"), "邮箱命中后泄露了未识别的项目");
        assertEquals(HIDDEN, reply.at(DESC).textValue());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "null", "number", "element", "object", "budget"})
    void invalidAdditionalRecordOrBudgetCannotPassThrough(String problem) throws Exception {
        var array = projects(3);
        var last = (ObjectNode) array.get(2);
        switch (problem) {
            case "missing" -> last.remove("name");
            case "null" -> last.putNull("description");
            case "number" -> last.put("description", 42);
            case "element" -> array.set(2, 42);
            case "object" -> ((ObjectNode) fixture.get("data")).putObject("projects").putObject("*").put("name", "合成项目");
            case "budget" -> {
                var policy = new ResponsePolicy(true, config.responsePolicy().routes(), 32, 500, 8, 256, 1024, 2000,
                        FieldResults.FailureMode.ERROR);
                config = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 5000, 1024, 2048, config.rules(), 64, policy, path);
            }
        }
        ordinary();
        request(502);
    }

    @Test void sameResponseChangesWithServerSideIdentityAndScene() throws Exception {
        var who = new AtomicReference<>(Persona.ORDINARY);
        app = ProxyApplication.withAuthorization(config, (id, route, pointer) -> mock(who.get(), id, pointer));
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
            for (var pointer : List.of(NAME, ID, "/data/student/email", FIRST, SECOND, DESC, "/data/projects/1/description")) {
                assertEquals(HIDDEN, protectedReply.at(pointer).textValue());
            }
        }
        app.close();
        assertTrue(app.auditStats().succeeded() > 0);
        assertEquals(0, app.auditStats().failed() + app.auditStats().dropped());
    }

    @Test void reorderedProjectsUseBusinessIdsInsteadOfPosition() throws Exception {
        var array = (ArrayNode) fixture.at("/data/projects");
        array.add(array.remove(0));
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> mock(Persona.MEMBER, id, p));
        var result = request(200);
        assertEquals(PROJECT, result.at(FIRST).asText());
        assertEquals("星河计划", result.at(SECOND).asText());
    }

    @Test void middleRecordDenialRejectsEntireResponse() throws Exception {
        var records = projects(5);
        businessIds.put(records.get(2), "denied-project");
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> "denied-project".equals(projectOf(id, p))
                ? AccessContext.ANONYMOUS : mock(Persona.FULL, id, p));
        request(403);
    }

    private ObjectNode policy(long version, String mode) throws IOException {
        var document = (ObjectNode) JSON.readTree(Files.readString(SAMPLE));
        return document.put("version", version).put("freeTextMode", mode);
    }

    @Test void explicitEntityModeDoesNotBypassAuthorizationOrExportRestrictions() throws Exception {
        var records = projects(3);
        ((ObjectNode) records.get(0)).put("description", MIXED);
        ((ObjectNode) records.get(1)).put("description", "🙂13800000000，student@example.com，13800000000");
        replace(policy(1, "ENTITY_ONLY").toString());
        var who = new AtomicReference<>(Persona.ORDINARY);
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> mock(who.get(), id, p));
        var result = request(200);
        assertEquals(MIXED.replace("student@", "s***@"), result.at(DESC).asText());
        assertEquals("🙂138****0000，s***@example.com，138****0000", result.at("/data/projects/1/description").asText());
        assertEquals(HIDDEN, result.at("/data/projects/2/description").asText());
        for (var persona : List.of(Persona.DOWNLOAD, Persona.SHARE)) {
            who.set(persona);
            for (var row : request(200).at("/data/projects")) assertEquals(HIDDEN, row.get("description").asText());
        }
    }

    @Test void requestPinsPolicyBeforeUpstreamResponds() throws Exception {
        for (var row:projects(2)) ((ObjectNode)row).put("description",MIXED);
        ordinary();
        holdResponse=true;
        try (var pool=Executors.newSingleThreadExecutor()) {
            var first=pool.submit(()->request(200));
            try {
                assertTrue(atOrigin.await(3,SECONDS));
                replace(policy(2,"ENTITY_ONLY").toString());
                await(()->app.maskingStatus().version()==2);
            } finally {
                upstreamGate.complete(null);
            }
            assertEquals(HIDDEN,first.get(3,SECONDS).at(DESC).asText());
        }
        assertEquals(MIXED.replace("student@", "s***@"),request(200).at(DESC).asText());
    }

    @Test void inFlightArrayUsesOneVersionWhileTextModeChanges() throws Exception {
        for (var row : projects(4)) ((ObjectNode) row).put("description", MIXED);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        app = ProxyApplication.withAuthorization(config, (id, route, pointer) -> {
            if (pointer.equals(DESC)) {
                entered.countDown();
                try {
                    if (!release.await(3, SECONDS)) return AccessContext.ANONYMOUS;
                } catch (InterruptedException stop) {
                    Thread.currentThread().interrupt();
                    return AccessContext.ANONYMOUS;
                }
            }
            return mock(Persona.ORDINARY, id, pointer);
        });
        try (var pool = Executors.newSingleThreadExecutor()) {
            var first = pool.submit(() -> request(200));
            try {
                assertTrue(entered.await(3, SECONDS));
                replace(policy(2, "ENTITY_ONLY").toString());
                await(() -> app.maskingStatus().version() == 2);
            } finally {
                release.countDown();
            }
            for (var row : first.get(3, SECONDS).at("/data/projects")) {
                assertEquals(HIDDEN, row.get("description").asText());
            }
        }
        for (var row : request(200).at("/data/projects")) {
            assertEquals(MIXED.replace("student@", "s***@"), row.get("description").asText());
        }
        replace(policy(3, "STRICT").toString());
        await(() -> app.maskingStatus().version() == 3);
        assertEquals(HIDDEN, request(200).at(DESC).asText());
    }

    @Test void hotReloadCannotNarrowOrReclassifyProtectedScope() throws Exception {
        projects(3);
        ordinary();
        for (String invalid : List.of("fixed", "removed", "reclassify", "invalidMode", "nullMode")) {
            var file = policy(2, "ENTITY_ONLY");
            var fields = (ObjectNode) file.at("/fields/~1education");
            var texts = (ArrayNode) file.at("/textPaths/~1education");
            switch (invalid) {
                case "fixed" -> texts.set(0, "/data/projects/0/description");
                case "removed" -> fields.remove("/data/projects/*/name");
                case "reclassify" -> {
                    fields.remove("/data/projects/*/name");
                    texts.add("/data/projects/*/name");
                }
                case "invalidMode" -> file.put("freeTextMode", "ALLOW");
                case "nullMode" -> file.putNull("freeTextMode");
            }
            long failures = app.maskingStatus().failures();
            replace(file.toString());
            await(() -> app.maskingStatus().failures() > failures);
            assertEquals(1, app.maskingStatus().version());
            assertEquals(PROJECT, request(200).at("/data/projects/2/name").textValue());
        }
    }

    @Test void emptyWildcardOnlyResponseStillChecksRootAccess() throws Exception {
        projects(0);
        var file = policy(1, "STRICT");
        ((ObjectNode) file.at("/fields/~1education")).remove(List.of(NAME, ID, "/data/student/email"));
        ((ObjectNode) fixture.get("data")).remove("student");
        replace(file.toString());
        var policy = new ResponsePolicy(true, Map.of("/education",
                List.of("/data/projects/*/name", "/data/projects/*/description")), 32, 500, 8, 256, 1024,
                2000, FieldResults.FailureMode.ERROR);
        config = new ProxyConfig(HOST, 0, HOST, origin.port(), 1000, 5000, 1024, 2048, config.rules(), 64, policy, path);
        var paths = new CopyOnWriteArrayList<String>();
        app = ProxyApplication.withAuthorization(config, (id, route, pointer) -> {
            paths.add(pointer);
            return paths.size() == 1 ? AccessContext.ANONYMOUS : mock(Persona.ORDINARY, id, pointer);
        });
        request(403);
        assertTrue(request(200).at("/data/projects").isEmpty());
        assertEquals(List.of("", ""), paths);
    }

    @Test void productionDefaultsDenyDespiteRoleHeaders() throws Exception {
        app = new ProxyApplication(config);
        assertEquals("BLOCKED", get(403).get("code").asText());
    }

    @Test void recordDenialDoesNotLeakOtherColumns() throws Exception {
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> "beta".equals(projectOf(id, p))
                ? AccessContext.ANONYMOUS : mock(Persona.FULL, id, p));
        get(403);
    }

    @Test void authorizationFailureDoesNotExposeText() throws Exception {
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> { throw new IllegalStateException("林禾"); });
        get(403);
    }

    @Test void invalidFieldFormatIsHiddenEvenForFullView() throws Exception {
        replace(Files.readString(SAMPLE).replace("\"/data/student/studentId\": \"STUDENT_ID\"",
                "\"/data/student/studentId\": \"ID_CARD\""));
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> mock(Persona.FULL, id, p));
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
            return mock(Persona.FULL, id, p);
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
        app = ProxyApplication.withAuthorization(config, (id, route, p) -> mock(Persona.ORDINARY, id, p));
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
