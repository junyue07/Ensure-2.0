package com.ensure.proxy.config;

import com.ensure.engine.SecurityRequestContext;

import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

public record ProxyConfig(String host, int port, String upstreamHost, int upstreamPort,
                          int connectTimeoutMs, int responseTimeoutMs, int maxRequestSize, int maxResponseSize,
                          RuleFileConfig rules, int auditQueueCapacity, ResponsePolicy responsePolicy, Path maskingPath,
                          AiConfig ai, AuthConfig auth, ServiceKey serviceKey, RemoteConfig remote, Sites.Transport transport) {
    public ProxyConfig(String host, int port, String upstreamHost, int upstreamPort, int connectTimeoutMs,
                       int responseTimeoutMs, int maxRequestSize, int maxResponseSize, RuleFileConfig rules,
                       int auditQueueCapacity, ResponsePolicy responsePolicy, Path maskingPath, AiConfig ai,
                       AuthConfig auth, ServiceKey serviceKey, RemoteConfig remote) {
        this(host,port,upstreamHost,upstreamPort,connectTimeoutMs,responseTimeoutMs,maxRequestSize,maxResponseSize,
                rules,auditQueueCapacity,responsePolicy,maskingPath,ai,auth,serviceKey,remote,null);
    }

    public String siteId() { return transport==null ? "single" : transport.site.siteId(); }
    public String authority() {
        return transport==null || transport.site.upstreamHostHeader().isEmpty()
                ? upstreamHost+":"+upstreamPort : transport.site.upstreamHostHeader();
    }
    public ProxyConfig(String host, int port, String upstreamHost, int upstreamPort, int connectTimeoutMs,
                       int responseTimeoutMs, int maxRequestSize, int maxResponseSize, RuleFileConfig rules,
                       int auditQueueCapacity, ResponsePolicy responsePolicy, Path maskingPath, AiConfig ai, AuthConfig auth) {
        this(host, port, upstreamHost, upstreamPort, connectTimeoutMs, responseTimeoutMs, maxRequestSize,
                maxResponseSize, rules, auditQueueCapacity, responsePolicy, maskingPath, ai, auth, null, null);
    }

    public record ServiceKey(String origin, String value) {
        static ServiceKey load(Path path) throws IOException {
            try (var input = Files.newInputStream(path)) {
                var bytes = input.readNBytes(256);
                var parts = new String(bytes, StandardCharsets.US_ASCII).lines().toList();
                if (bytes.length >= 256 || parts.size() != 2) throw new IllegalArgumentException("上游凭据格式无效");
                return new ServiceKey(parts.getFirst(), parts.getLast());
            }
        }
        @Override public String toString() { return "ServiceKey[redacted]"; }
    }
    public ProxyConfig(String host, int port, String upstreamHost, int upstreamPort, int connectTimeoutMs,
                       int responseTimeoutMs, int maxRequestSize, int maxResponseSize, RuleFileConfig rules,
                       int auditQueueCapacity, ResponsePolicy responsePolicy, Path maskingPath, AiConfig ai) {
        this(host, port, upstreamHost, upstreamPort, connectTimeoutMs, responseTimeoutMs, maxRequestSize,
                maxResponseSize, rules, auditQueueCapacity, responsePolicy, maskingPath, ai, null);
    }
    public ProxyConfig(String host, int port, String upstreamHost, int upstreamPort, int connectTimeoutMs,
                       int responseTimeoutMs, int maxRequestSize, int maxResponseSize, RuleFileConfig rules,
                       int auditQueueCapacity, ResponsePolicy responsePolicy, Path maskingPath) {
        this(host, port, upstreamHost, upstreamPort, connectTimeoutMs, responseTimeoutMs, maxRequestSize,
                maxResponseSize, rules, auditQueueCapacity, responsePolicy, maskingPath, AiConfig.OFF);
    }
    private static final int DEFAULT_AUDIT_CAPACITY = 1024;
    public ProxyConfig(String host, int port, String upstreamHost, int upstreamPort, int connectTimeoutMs,
                       int responseTimeoutMs, int maxRequestSize, int maxResponseSize) {
        this(host, port, upstreamHost, upstreamPort, connectTimeoutMs, responseTimeoutMs, maxRequestSize,
                maxResponseSize, new RuleFileConfig(Path.of("config/rules.json"), true, 3000), DEFAULT_AUDIT_CAPACITY);
    }

    public ProxyConfig(String host, int port, String upstreamHost, int upstreamPort, int connectTimeoutMs,
                       int responseTimeoutMs, int maxRequestSize, int maxResponseSize, RuleFileConfig rules,
                       int auditQueueCapacity) {
        this(host, port, upstreamHost, upstreamPort, connectTimeoutMs, responseTimeoutMs, maxRequestSize,
                maxResponseSize, rules, auditQueueCapacity, ResponsePolicy.OFF);
    }

    public ProxyConfig(String host, int port, String upstreamHost, int upstreamPort, int connectTimeoutMs,
                       int responseTimeoutMs, int maxRequestSize, int maxResponseSize, RuleFileConfig rules,
                       int auditQueueCapacity, ResponsePolicy responsePolicy) {
        this(host, port, upstreamHost, upstreamPort, connectTimeoutMs, responseTimeoutMs, maxRequestSize,
                maxResponseSize, rules, auditQueueCapacity, responsePolicy, null);
    }

    public ProxyConfig {
        String scheme=transport==null ? "http" : transport.scheme;
        boolean local="127.0.0.1".equals(host) && "127.0.0.1".equals(upstreamHost);
        if (transport!=null && !"https".equals(scheme)
                && (!"127.0.0.1".equals(upstreamHost) || !transport.site.upstreamCa().isEmpty()
                    || !transport.site.authorizationCa().isEmpty()))
            throw new IllegalArgumentException("明文上游仅限本地且不能指定 CA");
        if (remote != null) {
            if (auth!=null || serviceKey==null || maskingPath==null || (transport==null && port==upstreamPort)
                    || (!local && !"https".equals(scheme))
                    || !serviceKey.origin().equals(remote.origin()) || remote.timeoutMs()>=responseTimeoutMs)
                throw new IllegalArgumentException("远程授权需要唯一模式、可信上游及绑定凭据");
            remote.validate(responsePolicy);
        }
        if (serviceKey != null && ((auth == null && remote == null) || !serviceKey.value().matches("[A-Za-z0-9_-]{43}")
                || !(scheme + "://" + upstreamHost + ":" + upstreamPort).equals(serviceKey.origin()))) {
            throw new IllegalArgumentException("上游凭据要求启用认证、有效密钥和完全匹配的源站");
        }
        if (auth != null) {
            if (maskingPath == null || (!local && !"https".equals(scheme))) {
                throw new IllegalArgumentException("本地认证需要脱敏策略和受信任传输");
            }
            auth.validate(responsePolicy);
        }
        java.util.Objects.requireNonNull(responsePolicy, "缺少响应配置");
        if (ai.enabled() && (maskingPath == null || ai.timeoutMs() >= responsePolicy.timeoutMs()
                || ai.timeoutMs() >= responseTimeoutMs)) {
            throw new IllegalArgumentException("AI 需要脱敏策略且推理时限必须小于两层响应超时");
        }
        if (maskingPath != null) {
            if (!responsePolicy.enabled()) throw new IllegalArgumentException("masking.path 需要开启 response.enabled");
            maskingPath = maskingPath.toAbsolutePath().normalize();
        }
        range("audit.queue-capacity", auditQueueCapacity, 1, 65536);
        java.util.Objects.requireNonNull(rules, "缺少规则配置");
        validateHost(host, "proxy.host");
        validateHost(upstreamHost, "upstream.host");
        // 仅嵌入式测试允许请求操作系统随机分配监听端口。
        range("proxy.port", port, 0, 65535);
        range("upstream.port", upstreamPort, 1, 65535);
        range("proxy.connect-timeout-ms", connectTimeoutMs, 1, Integer.MAX_VALUE);
        range("proxy.response-timeout-ms", responseTimeoutMs, 1, Integer.MAX_VALUE);
        range("proxy.max-request-size", maxRequestSize, 1, SecurityRequestContext.MAX_BODY_BYTES);
        range("proxy.max-response-size", maxResponseSize, 1, Integer.MAX_VALUE - 8);
    }

    public String origin() {
        return (transport==null ? "http" : transport.scheme) + "://" + upstreamHost + ":" + upstreamPort;
    }

    /** 外部文件必须完整，避免错写配置时静默回退到默认上游。 */
    public static ProxyConfig load(String... args) throws IOException {
        return loadSite(null,args);
    }

    public static ProxyConfig loadSite(Sites.Site site, String... args) throws IOException {
        if (args.length > 1) throw new IllegalArgumentException("用法：java -jar ensure-proxy.jar [proxy.properties]");
        var props = new Properties();
        try (var stream = args.length == 0 ? ProxyConfig.class.getResourceAsStream("/proxy.properties")
                : Files.newInputStream(Path.of(args[0]))) {
            if (stream == null) throw new IOException("缺少 proxy.properties");
            props.load(new InputStreamReader(stream, StandardCharsets.UTF_8));
        }
        String scheme=required(props,"upstream.scheme").toLowerCase(java.util.Locale.ROOT);
        if (!"http".equals(scheme) && !(site!=null && "https".equals(scheme))) {
            throw new IllegalArgumentException("upstream.scheme 只支持 http");
        }
        int port = number(props, "proxy.port");
        range("proxy.port", port, 1, 65535);
        boolean reload = switch (required(props, "rules.reload-enabled").toLowerCase(java.util.Locale.ROOT)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException("rules.reload-enabled 必须为 true 或 false");
        };
        var rules = new RuleFileConfig(Path.of(required(props, "rules.path")), reload,
                number(props, "rules.reload-interval-ms"));
        for (String key : props.stringPropertyNames()) {
            if (key.startsWith("auth.") && !java.util.Set.of("auth.path","auth.mode","auth.remote-path").contains(key))
                throw new IllegalArgumentException("未知认证配置项");
            if (key.startsWith("ai.") && !key.equals("ai.path")) throw new IllegalArgumentException("未知 AI 配置项");
        }
        var ai = props.containsKey("ai.path") ? JsonRuleLoader.ai(Path.of(required(props, "ai.path"))) : AiConfig.OFF;
        boolean local=props.containsKey("auth.path");
        boolean external=props.containsKey("auth.remote-path");
        String mode=props.getProperty("auth.mode",local ? "LOCAL" : "PASSTHROUGH");
        if (local && external || !mode.equals(external ? "REMOTE" : local ? "LOCAL" : "PASSTHROUGH"))
            throw new IllegalArgumentException("认证模式冲突");
        return new ProxyConfig(required(props, "proxy.host"), port, required(props, "upstream.host"),
                number(props, "upstream.port"), number(props, "proxy.connect-timeout-ms"),
                number(props, "proxy.response-timeout-ms"), number(props, "proxy.max-request-size"),
                number(props, "proxy.max-response-size"), rules,
                props.containsKey("audit.queue-capacity") ? number(props, "audit.queue-capacity") : DEFAULT_AUDIT_CAPACITY,
                ResponsePolicy.load(props), props.containsKey("masking.path") ? Path.of(required(props, "masking.path")) : null, ai,
                props.containsKey("auth.path") ? AuthConfig.file(Path.of(required(props, "auth.path")), AuthConfig.class) : null,
                props.containsKey("upstream.credential-file")
                        ? ServiceKey.load(Path.of(required(props, "upstream.credential-file"))) : null,
                external ? AuthConfig.file(Path.of(required(props,"auth.remote-path")),RemoteConfig.class) : null,
                site==null ? null : new Sites.Transport(site,scheme));
    }

    private static String required(Properties props, String key) {
        String value = props.getProperty(key, "").strip();
        if (value.isEmpty()) throw new IllegalArgumentException("缺少配置项 " + key);
        return value;
    }

    static int number(Properties props, String key) {
        try {
            return Integer.parseInt(required(props, key));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + " 必须是整数");
        }
    }

    static void range(String key, int value, int min, int max) {
        if (value < min || value > max) throw new IllegalArgumentException(key + " 有效范围 " + min + ".." + max);
    }

    private static void validateHost(String value, String key) {
        try {
            if (value != null && value.equals(URI.create("http://" + value).getHost())) return;
        } catch (IllegalArgumentException ignored) {
            // 避免在错误消息中回显配置值。
        }
        throw new IllegalArgumentException(key + " 必须是独立主机名或 IP 地址");
    }
}
