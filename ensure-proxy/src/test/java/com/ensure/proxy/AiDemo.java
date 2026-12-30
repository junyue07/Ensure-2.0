package com.ensure.proxy;

import com.ensure.contracts.AccessScene;
import com.ensure.engine.masking.AccessContext;
import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.nio.file.Path;
import java.util.*;

/** 仅测试类路径可用。固定回环上游、虚构正文与服务端模拟身份。 */
public final class AiDemo {
    static final String HOST = "127.0.0.1";
    static final JsonMapper JSON = new JsonMapper();
    static final AccessContext READER = new AccessContext(true, "synthetic", "", false, false, AccessScene.VIEW,
            Set.of("education.read"), true, true, false);
    static final Map<String, String> RESPONSES = fixtures();

    private static Map<String, String> fixtures() {
        var data = new HashMap<String, String>();
        var student = JSON.createObjectNode();
        student.putObject("data").put("studentId","202300123456").put("email","student@example.com");
        data.put("student", student.toString());
        data.put("public", "{\"message\":\"普通公告\"}");
        data.put("normal", field("remark","今日会议议程调整，周五再讨论。"));
        data.put("research", field("description","🧭星河计划已于上周向社会公开。"));
        data.put("person", field("description","项目联络员林禾已提交材料。"));
        data.put("organization", field("abstract","李晓峰就职于远山智能研究院。"));
        data.put("mixed", field("content","林禾参与尚未公开的星河计划，联系邮箱为student@example.com。"));
        data.put("repeat", field("description","星河计划去年已公开，星河计划今年再次展出。"));
        data.put("dual", field("content","星河计划已于上周向社会公开，而云帆工程尚未公开。"));
        data.put("unicode", field("description","𠀀字展区的讲解员林禾介绍了月汐课题。"));
        data.put("long", field("content","保密".repeat(80)));
        var root = JSON.createObjectNode();
        var array = root.putArray("data");
        for (var text : List.of("星河计划已于上周向社会公开。", "项目云帆工程尚未公开。",
                "远舟工程定于下周首次向公众公开。", "项目《远舟工程》是否公开？暂未获得答复！")) {
            array.addObject().put("description", text).put("active", true);
        }
        data.put("projects", root.toString());
        for (int i = 0; i < 5; i++) array.add(array.get(0).deepCopy());
        data.put("many", root.toString());
        return Map.copyOf(data);
    }

    private static String field(String key, String value) {
        var root = JSON.createObjectNode();
        root.putObject("data").put(key, value).put("note", "保留原值").put("count", 1);
        return root.toString();
    }

    static DisposableServer upstream(int port) {
        return upstream(port, RESPONSES);
    }

    static DisposableServer upstream(int port, Map<String, String> fixtures) {
        return HttpServer.create().host(HOST).port(port).handle((req, res) -> {
            String path = req.uri().split("\\?", 2)[0];
            String body = path.startsWith("/demo/") ? fixtures.get(path.substring(6)) : null;
            if (body == null) return res.status(404).send();
            return res.header("Content-Type", "application/json; charset=UTF-8")
                    .header("ETag","\"old\"").header("Digest","old").sendString(Mono.just(body));
        }).bindNow();
    }

    static ProxyConfig local(int port, Path rules, Path mask, AiConfig ai) throws Exception {
        return new ProxyConfig(HOST, 0, HOST, port, 1000, 5000, 1024, 65536,
                new RuleFileConfig(rules, true, 50), 1024, mask == null ? ResponsePolicy.OFF : TestConfigFiles.demoResponse(),
                mask, ai);
    }

    static AiConfig real() {
        return new AiConfig(true, "../models", 2,16,8,500,4,1,32,5120);
    }

    public static void main(String[] args) throws Exception {
        var input = new Scanner(System.in);
        if (args.length == 1 && "upstream".equals(args[0])) {
            var origin = upstream(19090);
            try {
                System.out.println("模拟上游 127.0.0.1:19090，输入 q 退出");
                while (input.hasNextLine() && !"q".equals(input.nextLine())) { }
            } finally {
                origin.disposeNow();
            }
        } else if (args.length == 1 && "proxy".equals(args[0])) {
            var config = ProxyConfig.load("config/proxy-ai.example.properties");
            if (!HOST.equals(config.host()) || !HOST.equals(config.upstreamHost()) || config.upstreamPort() != 19090
                    || !config.ai().enabled()) throw new IllegalArgumentException("演示只支持固定本机上游和 AI");
            try (var app = ProxyApplication.withAuthorization(config, (id, route, path) -> READER)) {
                Runtime.getRuntime().addShutdownHook(new Thread(app::close, "demo-shutdown"));
                System.out.println("本地演示代理 " + app.port() + "，回车查看统计，输入 q 退出");
                while (input.hasNextLine() && !"q".equals(input.nextLine())) {
                    System.out.println(app.aiStats());
                    System.out.println(app.auditStats());
                }
            }
        } else throw new IllegalArgumentException("请选择 upstream 或 proxy");
    }
}
