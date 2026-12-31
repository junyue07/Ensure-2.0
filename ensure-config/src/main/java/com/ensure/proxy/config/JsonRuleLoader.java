package com.ensure.proxy.config;

import com.ensure.contracts.SecurityRule;
import com.ensure.engine.masking.MaskingPolicySnapshot;
import com.ensure.engine.ratelimit.BanPolicy;
import com.ensure.engine.ratelimit.RateLimitPolicy;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.type.LogicalType;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;

import static com.fasterxml.jackson.databind.DeserializationFeature.*;

/** 只处理外部格式。版本、规则及正则的业务校验仍由 RuleRepository 调用 RuleCompiler。 */
final class JsonRuleLoader {
    static final int MAX_FILE_BYTES = 256 * 1024;
    private static final ObjectMapper MAPPER = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(FAIL_ON_TRAILING_TOKENS, FAIL_ON_UNKNOWN_PROPERTIES, FAIL_ON_NUMBERS_FOR_ENUMS,
                    FAIL_ON_MISSING_CREATOR_PROPERTIES, FAIL_ON_NULL_CREATOR_PROPERTIES, FAIL_ON_NULL_FOR_PRIMITIVES)
            .disable(ACCEPT_FLOAT_AS_INT)
            .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
            .withCoercionConfig(LogicalType.Textual, config -> {
                for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();

    record Policy(long version, List<SecurityRule> rules, RateLimitPolicy rateLimit, BanPolicy ban) {
        Policy {
            rules = List.copyOf(rules);
        }
    }

    static byte[] read(Path path) throws IOException {
        if (!Files.isRegularFile(path)) throw new IOException("规则文件不存在或不是普通文件");
        try (var input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) throw new IOException("规则文件超过 256 KiB");
            return bytes;
        }
    }

    static <T> T strictRead(String json, Class<T> type) throws IOException {
        return MAPPER.readValue(json, type);
    }

    static AiConfig ai(Path file) throws IOException {
        try {
            var json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(read(file))).toString();
            return java.util.Objects.requireNonNull(MAPPER.readValue(json, AiConfig.class));
        } catch (IOException | RuntimeException invalid) {
            throw new IOException("AI 配置无效，请检查 ai.path 和推理容量参数", invalid);
        }
    }

    /** 脱敏策略和 WAF 共用严格的 UTF-8 JSON 解析器，但使用各自的版本和业务校验。 */
    static MaskingPolicySnapshot parseMasking(byte[] bytes, ResponsePolicy response) throws IOException {
        String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (!(MAPPER.readTree(json) instanceof ObjectNode root)) throw new IOException("缺少脱敏配置");
        if (!root.has("freeTextMode")) root.put("freeTextMode", "STRICT");
        if (!root.has("sources")) root.putObject("sources");
        var policy = MAPPER.treeToValue(root, MaskingPolicySnapshot.class);
        if (policy == null || !response.routes().keySet().containsAll(policy.fields().keySet())
                || !response.routes().keySet().containsAll(policy.textPaths().keySet())) {
            throw new IOException("未知脱敏路由");
        }
        for (var entry : response.routes().entrySet()) {
            var paths = new HashSet<>(policy.fields().getOrDefault(entry.getKey(), Map.of()).keySet());
            paths.addAll(policy.textPaths().getOrDefault(entry.getKey(), List.of()));
            if (!paths.equals(Set.copyOf(entry.getValue()))) throw new IOException("脱敏字段与保护路径不一致");
        }
        return policy;
    }

    static Policy parse(byte[] bytes) throws IOException {
        String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        if (!(MAPPER.readTree(json) instanceof ObjectNode root)) throw new IOException("缺少规则配置");
        // 仅补全旧版未声明的可选项。显式 null、非法类型和残缺的策略仍交给严格校验。
        if (!root.has("rateLimit")) root.set("rateLimit", MAPPER.valueToTree(RateLimitPolicy.OFF));
        if (!root.has("ban")) root.set("ban", MAPPER.valueToTree(BanPolicy.OFF));
        if (root.get("rateLimit") instanceof ObjectNode rate && !rate.has("routes")) rate.putObject("routes");
        if (root.get("ban") instanceof ObjectNode ban && !ban.has("maxTrackedIps")) {
            ban.put("maxTrackedIps", BanPolicy.OFF.maxTrackedIps());
        }
        return MAPPER.treeToValue(root, Policy.class);
    }
}
