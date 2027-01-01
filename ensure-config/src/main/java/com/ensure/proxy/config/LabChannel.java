package com.ensure.proxy.config;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.util.HexFormat;

/** 本机实验专用。固定地址、双向认证，密钥和实验内容均不进入日志。 */
public final class LabChannel {
    public static final int PORT = 18091;
    public static final String PATH = "/internal/analyze";
    public static final int LIMIT = 12288;
    public enum Scenario { PUBLIC, PRIVATE, MEMBER, DENIED, EXPORT }
    public enum Mode { CONFIGURED, RULE_ONLY, MODEL_ONLY, HYBRID }
    public record Input(String site, long version, String route, String path, String text, Mode mode,
                        Scenario first, Scenario second) {
        public boolean valid() {
            return site != null && site.matches("[a-zA-Z0-9_-]{1,64}") && version > 0
                    && route != null && route.length() <= 512 && path != null && path.length() <= 1024
                    && text != null && !text.isBlank() && text.getBytes(StandardCharsets.UTF_8).length <= 2048
                    && StandardCharsets.UTF_8.newEncoder().canEncode(text) && mode != null && first != null && second != null;
        }
        @Override public String toString() { return "LabInput"; }
    }
    public record Request(Input input, String digest, long timestamp, String nonce, String instance) {}
    private final SecretKeySpec key;
    private LabChannel(byte[] bytes) { key = new SecretKeySpec(bytes,"HmacSHA256"); }

    public static LabChannel configured() {
        String value = System.getenv("ENSURE_LAB_KEY_FILE");
        if (value == null || value.isBlank()) return null;
        try {
            Path file = Path.of(value);
            if (Files.size(file) == 32) return new LabChannel(Files.readAllBytes(file));
        } catch (Exception ignored) { }
        throw new IllegalStateException("实验通道密钥无效");
    }

    public String sign(String prefix, byte[] bytes) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            mac.update(prefix.getBytes(StandardCharsets.US_ASCII));
            return HexFormat.of().formatHex(mac.doFinal(bytes));
        } catch (GeneralSecurityException ex) { throw new IllegalStateException(); }
    }

    public boolean verify(String signature, String prefix, byte[] bytes) {
        return signature != null && MessageDigest.isEqual(signature.getBytes(StandardCharsets.US_ASCII),
                sign(prefix,bytes).getBytes(StandardCharsets.US_ASCII));
    }
}
