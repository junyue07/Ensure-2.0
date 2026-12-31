package com.ensure.admin;

import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class AdminApplicationTest {

    @Test
    void startsHttpServerAndClosesContext() throws Exception {
        // 只监听本机随机端口，避免占用开发环境的固定端口。
        var context = SpringApplication.run(AdminApplication.class,
                "--server.address=127.0.0.1", "--server.port=0",
                "--spring.datasource.url=jdbc:h2:mem:startup;DATABASE_TO_LOWER=TRUE");
        try (context; var client = HttpClient.newHttpClient()) {
            var web = assertInstanceOf(ServletWebServerApplicationContext.class, context);
            int port = web.getWebServer().getPort();
            assertTrue(port > 0);
            // 当前没有业务路由，404 表明请求已经到达真实的 HTTP 服务。
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/__startup_probe__"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.discarding());
            assertEquals(404, response.statusCode());
        }
        assertFalse(context.isActive());
    }
}
