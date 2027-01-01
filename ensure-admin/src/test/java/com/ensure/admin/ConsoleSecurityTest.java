package com.ensure.admin;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class ConsoleSecurityTest {
    @TempDir Path root;
    private static final ObjectMapper JSON=new ObjectMapper();
    private String url;

    private class Browser implements AutoCloseable {
        final HttpClient client=HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build();
        String csrf;
        JsonNode call(String method,String path,Object body,int status) throws Exception {
            var req=HttpRequest.newBuilder(URI.create(url+path)).header("Content-Type","application/json");
            if (csrf!=null) req.header("X-CSRF-TOKEN",csrf);
            var res=client.send(req.method(method,body==null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body))).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertEquals(status,res.statusCode(),path);
            var data=JSON.readTree(res.body());
            assertEquals(data.get("requestId").asText(),res.headers().firstValue("X-Request-Id").orElseThrow());
            assertTrue(res.headers().firstValue("Cache-Control").orElseThrow().contains("no-store"));
            return data.get("data");
        }
        void refresh() throws Exception { csrf=call("GET","/auth/csrf",null,200).get("token").asText(); }
        void login(String secret) throws Exception {
            refresh();
            call("POST","/auth/login",Map.of("username","console","password",secret),200);
            refresh();
        }
        public void close() { client.close(); }
    }

    @Test void rotatePasswordRevokesOtherSessionAndPersists() throws Exception {
        var file=root.resolve("bootstrap.pass");
        String password=Api.id(),next=Api.id();
        Files.writeString(file,password);
        String[] args={"--server.port=0","--ensure.bootstrap="+file,
                "--spring.datasource.url=jdbc:h2:file:"+root.resolve("db").toString().replace('\\','/')+";DATABASE_TO_LOWER=TRUE;TRACE_LEVEL_FILE=0"};
        try (var app=SpringApplication.run(AdminApplication.class,args); var a=new Browser(); var b=new Browser()) {
            url="http://127.0.0.1:"+((ServletWebServerApplicationContext)app).getWebServer().getPort()+"/api/admin";
            assertFalse(Files.exists(file));
            var db=app.getBean(JdbcTemplate.class);
            assertNotEquals(password,db.queryForObject("select password_hash from admin_user",String.class));
            a.call("GET","/overview",null,401);
            a.call("POST","/auth/login",Map.of("username","console","password",password),403);
            a.login(password);
            b.login(password);
            assertTrue(a.call("GET","/auth/me",null,200).get("permissions").toString().contains("LAB_ANALYZE"));
            assertFalse(new Accounts.Principal(2,"reader","audit",Accounts.Role.AUDITOR,1).permissions().contains("LAB_ANALYZE"));
            var input=Map.of("text","synthetic-only-not-for-audit");
            a.call("POST","/lab/analyze",input,503);
            b.csrf=null;
            b.call("POST","/lab/analyze",input,403);
            assertFalse(db.queryForList("select * from admin_operation_log").toString().contains(input.get("text")));
            a.call("GET","/users?pageSize=101",null,400);
            a.call("PUT","/auth/password",Map.of("currentPassword",password,"newPassword",next),200);
            b.call("GET","/auth/me",null,401);
            assertFalse(db.queryForList("select * from admin_operation_log").toString().contains(password));
        }
        try (var app=SpringApplication.run(AdminApplication.class,args); var client=new Browser()) {
            url="http://127.0.0.1:"+((ServletWebServerApplicationContext)app).getWebServer().getPort()+"/api/admin";
            client.login(next);
            var rows=client.call("GET","/users",null,200);
            assertEquals(1,rows.get("total").asInt());
            assertFalse(rows.get("items").get(0).has("password_hash"));
            client.call("POST","/auth/logout",null,200);
            client.call("GET","/auth/me",null,401);
        }
    }
}
