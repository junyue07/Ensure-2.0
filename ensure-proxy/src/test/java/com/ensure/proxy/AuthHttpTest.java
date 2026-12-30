package com.ensure.proxy;

import com.ensure.contracts.*;
import com.ensure.engine.masking.SensitiveDetector.*;
import com.ensure.proxy.config.*;
import org.junit.jupiter.api.Test;
import java.io.*;
import java.net.Socket;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static com.ensure.contracts.ProjectContext.State.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static com.ensure.proxy.AiDemo.*;
import static com.ensure.proxy.AuthDemo.*;
import static java.nio.charset.StandardCharsets.*;
import static org.junit.jupiter.api.Assertions.*;

class AuthHttpTest extends AuthHttpSupport {
    // 授权隔离测试只控制模型输出。另在 AuthHttpIT 执行冻结模型的全流程。
    private static List<Result> detect(List<TextCandidate> items) {
        var state = new ProjectContext(DISCLOSED, Map.of(DISCLOSED,1., UNDISCLOSED,0., PLANNED,0., UNKNOWN,0.));
        return items.stream().map(i -> new Result(Status.COMPLETE, List.of(new SensitiveEntity(
                i.itemId()+":0", i.itemId(), SensitiveType.PROJECT, 0, 4, DetectionSource.NER, state)))).toList();
    }

    @Test void invalidCredentialsAndLocalProtocolNeverReachUpstream() throws Exception {
        start(AuthHttpTest::detect);
        var invalid = post("student01", UUID.randomUUID().toString(),401);
        var missing = post("unregistered",password,401);
        assertEquals("LOGIN_FAILED",invalid.get("code").asText());
        assertEquals(invalid.get("message"),missing.get("message"));
        get(LOGIN,null,405);
        send(request(ME,null).POST(BodyPublishers.noBody()),405);
        send(request(LOGIN,null).POST(BodyPublishers.ofString("{}")),415);
        for (String payload : List.of("{}", "null","[1]", "{\"username\":true,\"password\":1}",
                "{\"username\":\"a\",\"username\":\"b\",\"password\":\"c\"}",
                "{\"username\":\"a\",\"password\":\"b\",\"roles\":[]}")) {
            send(request(LOGIN,null).header("Content-Type","application/json").POST(BodyPublishers.ofString(payload)),400);
        }
        send(request(LOGIN,null).header("Content-Type","application/json")
                .POST(BodyPublishers.ofString("x".repeat(2049))),413);
        String token = login("student01");
        var other = login("student01");
        assertFalse(token.equals(other));
        logout(other);
        get(ME,token,200);
        get(ME,null,401);
        get(PROJECTS,"invalid",401);
        get(PROJECTS,Base64.getUrlEncoder().withoutPadding().encodeToString(new byte[32]),401);
        for (String value : List.of("", "Basic x", "Bearer", "Bearer  " + token, "Bearer " + token + ",x")) {
            send(request(PROJECTS,null).header("Authorization",value),401);
        }
        send(request(PROJECTS,token).header("Authorization","Bearer " + token),401);
        send(request(PROJECTS,token).header("Authorization","Bearer " + other),401);
        get(PROJECTS+"?access_token="+token,null,400);
        get("/api/research/%70rojects",null,400);
        get("/api/research/projects/",null,404);
        get(EXPORT,token,403);
        assertEquals(0,forwarded.get());
        assertEquals(0,app.aiStats().requests());
        var result = send(request(PROJECTS+"?admin=true&member=P002",token).header("X-Role","ADMIN")
                .header("X-Project-Member","true").header("X-Published","true")
                .header("Cookie","roles=ADMIN").header("X-Request-ID","same"),200);
        assertTrue(result.at(ROW).asText().contains("[科研项目]"));
        assertEquals(1,forwarded.get());
    }

    @Test void invalidRecordsAndOrderCannotTransferGrants() throws Exception {
        start(AuthHttpTest::detect);
        var token = login("member01");
        var first = JSON.createObjectNode().put("projectId","P002").put("description","同名工程尚未发布。");
        var second = first.deepCopy().put("projectId","P003");
        var root = JSON.createObjectNode();
        var list = root.putArray("data");
        list.add(first).add(second);
        for (int i=0;i<2;i++) {
            body.set(root.toString());
            var data = get(PROJECTS,token,200).get("data");
            assertEquals("同名工程尚未发布。",data.get(i).get("description").asText());
            assertEquals("[科研项目]尚未发布。",data.get(1-i).get("description").asText());
            list.removeAll().add(second).add(first);
        }
        for (var bad : List.of(second.deepCopy().put("projectId","P002"),second.deepCopy().put("projectId","none"),
                second.deepCopy().put("projectId",2),second.deepCopy().removeAll().put("description","同名工程"))) {
            list.removeAll().add(first).add(bad);
            body.set(root.toString());
            get(PROJECTS,token,403);
        }
        assertEquals(2,app.aiStats().requests());
    }

    @Test void concurrentAndKeepAliveRequestsDoNotShareIdentity() throws Exception {
        start(AuthHttpTest::detect);
        String member = login("member01"), other = login("member02");
        try (var socket = new Socket(HOST,app.port())) {
            socket.setSoTimeout(5000);
            var reader = new DataInputStream(socket.getInputStream());
            for (String token : List.of(member,other,"")) {
                String header = token.isEmpty() ? "" : "Authorization: Bearer " + token + "\r\n";
                socket.getOutputStream().write(("GET " + PROJECTS + " HTTP/1.1\r\nHost: localhost\r\n"
                        + header + "X-Request-ID: same\r\n\r\n").getBytes(US_ASCII));
                var reply = readResponse(reader);
                if (token.isEmpty()) assertEquals("UNAUTHORIZED",reply.path("code").textValue());
                else assertEquals(token.equals(other),reply.at(ROW).asText().contains("[科研项目]"));
            }
        }
        try (var threads = Executors.newFixedThreadPool(4)) {
            var jobs = new ArrayList<Future<?>>();
            for (int i=0; i<24; i++) {
                boolean cloud = i%2==0;
                jobs.add(threads.submit(() -> {
                    var data = send(request(PROJECTS,cloud ? member : other).header("X-Request-ID","same"),200);
                    assertEquals(!cloud,data.at(ROW).asText().contains("[科研项目]"));
                    assertEquals(cloud,data.at("/data/2/description").asText().contains("[科研项目]"));
                    return null;
                }));
            }
            for (var job : jobs) job.get(10,TimeUnit.SECONDS);
        }
        assertEquals(26,forwarded.get());
        assertEquals(26,app.aiStats().successes());
    }

    private static com.fasterxml.jackson.databind.JsonNode readResponse(DataInputStream stream) throws IOException {
        var head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            head.append((char)stream.readUnsignedByte());
            if (head.length()>8192) throw new IOException("响应头过长");
        }
        int size = head.toString().lines().filter(s -> s.regionMatches(true,0,"Content-Length:",0,15))
                .mapToInt(s -> Integer.parseInt(s.substring(15).trim())).findFirst().orElseThrow();
        return JSON.readTree(stream.readNBytes(size));
    }

    @Test void disableRevokesSessionsAndReloadUpdatesRoles() throws Exception {
        start(AuthHttpTest::detect);
        String token = login("admin01");
        var old = accounts.getLast();
        accounts.set(4,new AuthConfig.Account(old.userId(),old.username(),old.passwordHash(),true,Set.of("STUDENT")));
        save();
        app.reloadAccounts();
        get(EXPORT,token,403);
        Files.writeString(java.nio.file.Path.of(auth.accountsPath()),"{}");
        assertThrows(IOException.class,app::reloadAccounts);
        get(ME,token,200);
        accounts.set(4,new AuthConfig.Account(old.userId(),old.username(),old.passwordHash(),false,old.roles()));
        save();
        app.reloadAccounts();
        get(ME,token,401);
        assertEquals("LOGIN_FAILED",post("admin01",password,401).get("code").asText());
        accounts.set(4,old);
        save();
        app.reloadAccounts();
        get(ME,token,401);
    }

    @Test void loginQuotaIsIndependentOfSessionLimit() throws Exception {
        auth = new AuthConfig(auth.accountsPath(),1800,1,2,auth.permissions(),auth.routes(),auth.projects());
        start(AuthHttpTest::detect);
        String token = login("student01");
        assertEquals("SESSION_LIMIT",post("teacher01",password,503).get("code").asText());
        assertEquals("LOGIN_LIMIT",post("student01",password,429).get("code").asText());
        get(ME,token,200);
        assertEquals(0,forwarded.get());
        app.close();
        AiHttpSupport.await(() -> Thread.getAllStackTraces().keySet().stream()
                .noneMatch(t -> t.isAlive() && t.getName().startsWith("auth-password-")));
    }

    @Test void timeoutHidesEvenAdminAndNextRequestHasItsOwnGrants() throws Exception {
        var slow = new AtomicBoolean(true);
        var release = new CountDownLatch(1);
        start(items -> {
            if (slow.getAndSet(false)) {
                try { release.await(5,TimeUnit.SECONDS); }
                catch (InterruptedException e) { throw new IllegalStateException(e); }
            }
            return detect(items);
        });
        String admin = login("admin01"), student = login("student01");
        try {
            for (var row : get(PROJECTS,admin,200).get("data")) assertEquals(HIDDEN,row.get("description").asText());
        } finally {
            release.countDown();
        }
        assertTrue(get(PROJECTS,student,200).at(ROW).asText().contains("[科研项目]"));
        assertEquals(1,app.aiStats().timeouts());
    }
}
