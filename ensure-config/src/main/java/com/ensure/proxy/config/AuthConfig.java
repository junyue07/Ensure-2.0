package com.ensure.proxy.config;

import com.ensure.contracts.AccessScene;
import com.ensure.proxy.auth.PasswordHash;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Pattern;

/** 启用时固定可信业务路由和资源目录。密码文件独立加载。 */
public record AuthConfig(String accountsPath, int sessionSeconds, int maxSessions, int loginsPerMinute,
                         Map<String, Set<String>> permissions, Map<String, Route> routes, Map<String, Project> projects) {
    private static final Pattern ID = Pattern.compile("[a-zA-Z0-9_-]{1,64}");
    public enum Kind { PROJECTS, STUDENT }
    public record Route(Kind kind, AccessScene scene) {}
    public record Project(boolean published, Set<String> members) {
        public Project {
            members = Set.copyOf(members);
            members.forEach(AuthConfig::checkId);
        }
    }
    public record Account(String userId, String username, PasswordHash passwordHash, boolean enabled, Set<String> roles) {
        public Account {
            checkId(userId);
            checkId(username);
            Objects.requireNonNull(passwordHash);
            roles = Set.copyOf(roles);
            if (roles.isEmpty()) throw new IllegalArgumentException("账户角色为空");
        }
        @Override public String toString() { return "Account[redacted]"; }
    }
    public record Accounts(List<Account> users) {
        public Accounts { users = List.copyOf(users); }
    }

    public AuthConfig {
        if (accountsPath.isBlank()) throw new IllegalArgumentException("缺少账户路径");
        ProxyConfig.range("sessionSeconds", sessionSeconds, 1, 86400);
        ProxyConfig.range("maxSessions", maxSessions, 1, 10000);
        ProxyConfig.range("loginsPerMinute", loginsPerMinute, 1, 120);
        var grants = new HashMap<String, Set<String>>();
        permissions.forEach((role, values) -> {
            checkId(role);
            grants.put(role, Set.copyOf(values));
        });
        permissions = Map.copyOf(grants);
        routes = Map.copyOf(routes);
        projects = Map.copyOf(projects);
        projects.keySet().forEach(AuthConfig::checkId);
        if (routes.isEmpty() || routes.keySet().stream().anyMatch(p -> !p.matches("/api/[a-zA-Z0-9_-]+(/[a-zA-Z0-9_-]+)*"))) {
            throw new IllegalArgumentException("受保护路由无效");
        }
    }

    private static void checkId(String id) {
        if (!ID.matcher(id).matches()) throw new IllegalArgumentException("身份或资源标识无效");
    }

    public void validate(ResponsePolicy response) {
        if (!response.enabled() || !routes.keySet().equals(response.routes().keySet())) {
            throw new IllegalArgumentException("认证路由必须与响应保护路由一致");
        }
        routes.forEach((path, rule) -> {
            var expected = rule.kind() == Kind.PROJECTS ? Set.of("/data/*/description")
                    : Set.of("/data/studentId", "/data/email");
            var pointers = Set.copyOf(response.routes().get(path));
            boolean studentArray = rule.kind() == Kind.STUDENT
                    && pointers.containsAll(Set.of("/data/*/studentId", "/data/*/email"))
                    && pointers.stream().allMatch(p -> p.startsWith("/data/*/"));
            if (!expected.equals(pointers) && !studentArray) {
                throw new IllegalArgumentException("资源类型与保护字段不一致");
            }
        });
    }

    public Map<String, Account> accounts() throws IOException {
        var users = file(Path.of(accountsPath), Accounts.class).users();
        var ids = new HashSet<String>();
        var byName = new HashMap<String, Account>();
        for (var account : users) {
            if (!ids.add(account.userId()) || byName.put(account.username(), account) != null
                    || !permissions.keySet().containsAll(account.roles())) {
                throw new IOException("账户重复或角色未定义");
            }
        }
        if (users.isEmpty() || projects.values().stream().anyMatch(p -> !ids.containsAll(p.members()))) {
            throw new IOException("账户为空或项目成员缺少对应账户");
        }
        return Map.copyOf(byName);
    }

    public static <T> T file(Path path, Class<T> type) throws IOException {
        try {
            return decode(JsonRuleLoader.read(path), type);
        } catch (RuntimeException | IOException invalid) {
            throw new IOException("认证配置缺失或格式无效");
        }
    }

    public static <T> T decode(byte[] bytes, Class<T> type) throws IOException {
        var text = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes));
        return Objects.requireNonNull(JsonRuleLoader.strictRead(text.toString(), type));
    }
}
