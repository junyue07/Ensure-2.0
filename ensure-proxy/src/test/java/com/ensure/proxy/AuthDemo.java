package com.ensure.proxy;

import com.ensure.proxy.auth.PasswordHash;
import com.ensure.proxy.config.AuthConfig;
import com.ensure.proxy.config.ProxyConfig;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.function.Supplier;

import static com.ensure.proxy.AiDemo.*;

/** 仅本机测试入口。每次返回相同的原始数据，模拟上游不接触用户身份。 */
public final class AuthDemo {
    static final String PROJECTS = "/api/research/projects";
    static final String DATA = """
        {"data":[
          {"projectId":"P001","description":"星河计划已于上周向社会公开。"},
          {"projectId":"P002","description":"项目云帆工程尚未公开。"},
          {"projectId":"P003","description":"远舟工程定于下周首次向公众公开。"},
          {"projectId":"P004","description":"项目《晨曦计划》是否公开？暂未获得答复！"}
        ]}
        """;

    static DisposableServer upstream(int port, Supplier<String> projects, Runnable onRequest) {
        return HttpServer.create().host(HOST).port(port).handle((request, response) -> {
            onRequest.run();
            if (request.requestHeaders().contains("Authorization") || request.requestHeaders().contains("Cookie")) {
                return response.status(400).send();
            }
            String body = switch (request.uri().split("\\?",2)[0]) {
                case PROJECTS, "/api/research/export", "/api/research/share" -> projects.get();
                case "/api/student" -> RESPONSES.get("student");
                case "/public" -> RESPONSES.get("public");
                default -> null;
            };
            if (body == null) return response.status(404).send();
            return response.header("Content-Type","application/json; charset=UTF-8").sendString(Mono.just(body));
        }).bindNow();
    }

    record Template(List<Entry> users) {}
    record Entry(String userId, String username, boolean enabled, Set<String> roles) {}

    /** 仅首次创建。交互模式使用隐藏输入，脚本模式经标准输入传入随机口令。 */
    private static void init(Path path, BufferedReader input) throws IOException {
        if (Files.exists(path)) throw new IOException("账户文件已存在，不覆盖");
        var template = AuthConfig.file(Path.of("config/accounts.example.json"),Template.class);
        if (input == null && System.console() == null) throw new IOException("需要交互终端");
        var users = new ArrayList<AuthConfig.Account>();
        for (var row : template.users()) {
            char[] password = input != null ? Objects.requireNonNull(input.readLine()).toCharArray()
                    : System.console().readPassword("%s (12-128): ",row.username());
            try {
                users.add(new AuthConfig.Account(row.userId(),row.username(),PasswordHash.create(password),
                        row.enabled(),row.roles()));
            } finally {
                Arrays.fill(password,'\0');
            }
        }
        Files.createDirectories(path.getParent());
        Files.write(path, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(new AuthConfig.Accounts(users)),
                StandardOpenOption.CREATE_NEW);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 1 && "init".equals(args[0])) {
            init(Path.of("config/local/accounts.json"), null);
            System.out.println("已创建本地账户");
            return;
        }
        var config = ProxyConfig.load("config/proxy-auth.example.properties");
        if (config.auth() == null || !config.ai().enabled() || config.upstreamPort() != 19092 || config.port() != 18082) {
            throw new IllegalArgumentException("请使用完整本地认证演示配置");
        }
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        if (args.length == 0) {
            serve(config, input);
            return;
        }
        if (args.length != 1 || !"temporary".equals(args[0])) throw new IllegalArgumentException("未知演示模式");
        var path = Path.of("config/local", "demo-" + UUID.randomUUID() + ".json");
        init(path, input);
        try {
            var a = config.auth();
            var temp = new AuthConfig(path.toString(),a.sessionSeconds(),a.maxSessions(),a.loginsPerMinute(),
                    a.permissions(),a.routes(),a.projects());
            serve(new ProxyConfig(config.host(),config.port(),config.upstreamHost(),config.upstreamPort(),
                    config.connectTimeoutMs(),config.responseTimeoutMs(),config.maxRequestSize(),config.maxResponseSize(),
                    config.rules(),config.auditQueueCapacity(),config.responsePolicy(),config.maskingPath(),config.ai(),temp),input);
        } finally {
            Files.deleteIfExists(path);
        }
    }

    private static void serve(ProxyConfig config, BufferedReader input) throws Exception {
        var origin = upstream(config.upstreamPort(), () -> DATA, () -> {});
        try (var app = new ProxyApplication(config)) {
            Runtime.getRuntime().addShutdownHook(new Thread(app::close, "auth-demo-shutdown"));
            System.out.println("READY 127.0.0.1:" + app.port() + "  r 重载账户，q 退出");
            String command;
            while ((command = input.readLine()) != null) {
                if ("q".equals(command)) break;
                if ("r".equals(command)) {
                    try {
                        app.reloadAccounts();
                        System.out.println("账户已重载");
                    } catch (IOException invalid) {
                        System.out.println("账户重载失败，保留旧配置");
                    }
                }
            }
        } finally {
            origin.disposeNow();
        }
    }
}
