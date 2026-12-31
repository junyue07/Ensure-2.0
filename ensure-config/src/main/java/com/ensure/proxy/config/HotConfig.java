package com.ensure.proxy.config;

import com.ensure.engine.RuleRepository;
import com.ensure.engine.masking.MaskingPolicySnapshot;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;

/** 只承载两类可发布的配置。原始字节用于摘要，结构比较单独去掉受控版本字段。 */
public enum HotConfig {
    SECURITY_RULES, MASKING_POLICIES;

    public static final int LIMIT=JsonRuleLoader.MAX_FILE_BYTES;
    private static final ObjectMapper JSON=new ObjectMapper();
    public record Details(long version,int count) {}
    public record Receipt(String siteId, HotConfig configType, String instanceId, long pid, long startedAt,
                          String pathHash, long loadedVersion, String loadedSha256, long lastAttemptVersion,
                          String lastAttemptSha256, String result, long attemptedAt, long updatedAt, String errorCode) {
        public boolean live(long now) {
            return now>=updatedAt && now-updatedAt<6000 && ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                    .flatMap(p->p.info().startInstant()).map(t->t.toEpochMilli()==startedAt).orElse(false);
        }
    }

    public Path path(ProxyConfig config) {
        return this==SECURITY_RULES ? config.rules().path() : config.maskingPath();
    }

    public Path receipt(Path root,String site) {
        if (!site.matches("[a-z][a-z0-9-]{0,47}")) throw new IllegalArgumentException();
        return root.resolve(site).resolve(name()+".json");
    }

    public static String hash(byte[] bytes) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
        catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    public static String pathHash(Path path) {
        return hash(path.toAbsolutePath().normalize().toString().getBytes(StandardCharsets.UTF_8));
    }

    public static byte[] read(Path path) throws IOException { return JsonRuleLoader.read(path); }

    public static ObjectNode object(byte[] bytes) throws IOException {
        if (bytes.length>LIMIT) throw new IOException();
        String text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        var tree=JsonRuleLoader.strictRead(text,JsonNode.class);
        if (!(tree instanceof ObjectNode node) || !node.path("version").isIntegralNumber()
                || !node.path("version").canConvertToLong() || node.path("version").longValue()<1) throw new IOException();
        return node;
    }

    public Details validate(byte[] bytes, ProxyConfig config, byte[] previous) throws IOException {
        object(bytes);
        if (this==SECURITY_RULES) {
            var p=JsonRuleLoader.parse(bytes);
            var repo=new RuleRepository(p.version(),p.rules(),p.rateLimit(),p.ban());
            if (previous!=null && p.version()<=object(previous).path("version").longValue()) throw new IOException();
            return new Details(repo.current().version(),p.rules().size());
        }
        var old=previous==null ? null : JsonRuleLoader.parseMasking(previous,config.responsePolicy());
        var next=mask(bytes,config.responsePolicy(),config.ai().enabled(),old);
        return new Details(next.version(),next.policies().size());
    }

    static MaskingPolicySnapshot mask(byte[] bytes,ResponsePolicy response,boolean aiEnabled,
                                      MaskingPolicySnapshot old) throws IOException {
        var next=JsonRuleLoader.parseMasking(bytes,response);
        for (var route : next.textPaths().entrySet()) {
            for (var path : route.getValue()) {
                var source = next.source(route.getKey(), path);
                if (!aiEnabled && source != MaskingPolicySnapshot.Source.RULE_ONLY) {
                    throw new IOException("配置了模型字段但未开启 AI");
                }
                if (old != null && source != old.source(route.getKey(), path)
                        && source != MaskingPolicySnapshot.Source.HYBRID) {
                    throw new IOException("热更新不得移除已有识别来源");
                }
            }
        }
        if (old != null && next.version() <= old.version()) throw new IllegalArgumentException("脱敏版本必须递增");
        // 路径集合已与启动配置逐项核对。还要禁止热更新移除类型约束或把整字段改为自由文本。
        if (old != null && !old.fields().equals(next.fields())) {
            throw new IllegalArgumentException("变更保护字段类型或分类需要重启");
        }
        return next;
    }

    /** 同目录临时文件落盘后进行一次替换，文件系统不支持原子移动时直接失败。 */
    public static void replace(Path path,byte[] bytes) throws IOException {
        Path temp=Files.createTempFile(path.toAbsolutePath().getParent(),".ensure-", ".tmp");
        try {
            try (var out=FileChannel.open(temp,StandardOpenOption.WRITE)) {
                var input=ByteBuffer.wrap(bytes);
                while (input.hasRemaining()) out.write(input);
                out.force(true);
            }
            Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp); }
    }

    public static Receipt receiptAt(Path path) throws IOException {
        return AuthConfig.decode(read(path),Receipt.class);
    }

    public static void write(Path path,Receipt receipt) throws IOException {
        Files.createDirectories(path.getParent());
        replace(path, JSON.writeValueAsBytes(receipt));
    }
}
