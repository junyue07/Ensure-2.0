package com.ensure.proxy;

import com.ensure.contracts.AccessScene;
import com.ensure.engine.masking.AccessContext;
import com.ensure.proxy.config.ProxyConfig;
import java.util.*;

import static com.ensure.proxy.AiDemo.*;
import static com.ensure.contracts.AccessScene.*;

/** 只在测试类路径运行。上游与授权清单来自同一份不可变、虚构的单项目记录。 */
public final class SemanticDemo {
    private record Row(String id, String project, boolean eligible, String description) {}
    private static final Row STAR = new Row("news", "star", true, "星河计划已于上周向社会公开。");
    private static final Row CLOUD = new Row("memo", "cloud", true, "项目云帆工程尚未公开。");
    private static final Row VOYAGE = new Row("schedule", "voyage", true, "远舟工程定于下周首次向公众公开。");
    private static final Row QUERY = new Row("question", "voyage", true, "项目《远舟工程》是否公开？暂未获得答复！");
    private static final List<Row> FOUR = List.of(STAR, CLOUD, VOYAGE, QUERY);

    private record Scenario(List<Row> rows, AccessScene scene, Set<String> permissions, Set<String> projects) {
        AccessContext access(Row row) {
            boolean member = projects.contains(row.project()) && permissions.contains("project.read");
            boolean view = member || (row.eligible() && permissions.contains("education.read"));
            return new AccessContext(true, row.id(), row.project(), member, row.eligible(), scene, permissions,
                    true, true, scene == VIEW && view);
        }
    }

    private static Scenario reader(List<Row> rows) {
        return new Scenario(rows, VIEW, Set.of("education.read"), Set.of());
    }

    private static Scenario member(AccessScene scene) {
        return new Scenario(FOUR, scene, Set.of("education.read", "project.read"), Set.of("cloud"));
    }

    private static final Map<String, Scenario> CASES = Map.of(
            "semantic", reader(FOUR),
            "semantic-restricted", reader(List.of(new Row("draft", "star", false, STAR.description()))),
            "semantic-denied", new Scenario(List.of(STAR), VIEW, Set.of(), Set.of()),
            "semantic-member", member(VIEW),
            "semantic-export", member(EXPORT),
            "semantic-share", member(EXTERNAL_SHARE),
            "semantic-same", reader(List.of(STAR, new Row("check", "star", true, "星河计划是否公开，暂时无法确认。"))));

    static final Map<String, String> BODIES;
    private static final Map<String, Map<String, AccessContext>> GRANTS;
    static {
        var bodies = new HashMap<String, String>();
        var grants = new HashMap<String, Map<String, AccessContext>>();
        CASES.forEach((name, scenario) -> {
            var root = JSON.createObjectNode();
            var data = root.putArray("data");
            var pointers = new HashMap<String, AccessContext>();
            for (var row : scenario.rows()) {
                // 下标只定位当前响应字段，成员权限查可信项目 ID。
                pointers.put("/data/" + data.size() + "/description", scenario.access(row));
                data.addObject().put("description", row.description()).put("active", true);
            }
            bodies.put(name, root.toString());
            grants.put("/demo/" + name, Map.copyOf(pointers));
        });
        // 多项目正文无逐实体授权绑定，整字段不提供公开或成员资格。
        bodies.put("dual", RESPONSES.get("dual"));
        grants.put("/demo/dual", Map.of("/data/content", READER));
        BODIES = Map.copyOf(bodies);
        GRANTS = Map.copyOf(grants);
    }

    static AccessContext resolve(String id, String route, String pointer) {
        return GRANTS.getOrDefault(route, Map.of()).getOrDefault(pointer, AccessContext.ANONYMOUS);
    }

    public static void main(String[] args) throws Exception {
        var config = ProxyConfig.load("config/proxy-semantic.example.properties");
        if (!HOST.equals(config.host()) || !HOST.equals(config.upstreamHost()) || config.upstreamPort() != 19091
                || !config.ai().enabled() || !config.responsePolicy().routes().keySet().equals(GRANTS.keySet())) {
            throw new IllegalArgumentException("只允许完整配置的本机语义演示");
        }
        var origin = upstream(config.upstreamPort(), BODIES);
        try (var app = ProxyApplication.withAuthorization(config, SemanticDemo::resolve)) {
            Runtime.getRuntime().addShutdownHook(new Thread(app::close, "semantic-shutdown"));
            System.out.println("语义演示代理 " + app.port() + "，回车查看统计，输入 q 退出");
            var input = new Scanner(System.in);
            while (input.hasNextLine() && !"q".equals(input.nextLine())) System.out.println(app.aiStats());
        } finally {
            origin.disposeNow();
        }
    }
}
