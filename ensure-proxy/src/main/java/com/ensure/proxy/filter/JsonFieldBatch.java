package com.ensure.proxy.filter;

import com.ensure.contracts.FieldProcessingResult;
import com.ensure.contracts.TextCandidate;
import com.ensure.engine.FieldResults;
import com.ensure.proxy.config.ResponsePolicy;
import com.ensure.proxy.exception.ProxyFailure;
import com.ensure.proxy.config.ProtectionPath;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 仅在单次响应内持有树与节点引用，异步处理器只能看到不可变候选列表。 */
record JsonFieldBatch(JsonNode root, List<TextCandidate> items, List<Target> targets) {
    record Target(JsonNode parent, String name, int index) {
        void write(String text) {
            if (parent instanceof ObjectNode object) object.put(name, text);
            else ((ArrayNode) parent).set(index, text);
        }
    }

    static JsonMapper mapper(ResponsePolicy policy) {
        // 每个节点最多对应字段名、开始和结束三个 token，建树前先约束解析器的工作量。
        var constraints = StreamReadConstraints.builder().maxNestingDepth(policy.maxDepth())
                .maxTokenCount(3L * policy.maxNodes()).build();
        var mapper = JsonMapper.builder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS, DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .disable(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES).build();
        mapper.getFactory().setStreamReadConstraints(constraints);
        return mapper;
    }

    static JsonFieldBatch parse(JsonMapper mapper, ResponsePolicy policy, String requestId,
                                List<ProtectionPath> pointers, byte[] body) throws IOException {
        String json = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
        JsonNode root = mapper.readTree(json);
        if (root == null || !root.isContainerNode()) throw new IOException("需要 JSON 对象或数组");
        count(root, policy.maxNodes());
        var items = new ArrayList<TextCandidate>(pointers.size());
        var targets = new ArrayList<Target>(pointers.size());
        int budget = policy.maxTotalLength();
        for (var path : pointers) {
            JsonNode array = path.array() == null ? null : root.at(path.array());
            if (array != null && !array.isArray()) throw new IOException("通配段需要数组");
            int size = array == null ? 1 : array.size();
            // 在展开前核对剩余配额。单个通配段不会产生多层数组的组合中间集。
            if (size > policy.maxFields() - items.size()) throw new IOException("展开字段数超限");
            var field = path.field();
            for (int i = 0; i < size; i++) {
                JsonNode base = array == null ? root : array.get(i);
                JsonNode node = base.at(field);
                if (!node.isTextual()) throw new IOException("必需字段缺失或类型异常");
                String text = node.textValue();
                int length = text.codePointCount(0, text.length());
                if (length > policy.maxTextLength() || length > budget) throw new IOException("候选文本超限");
                budget -= length;
                String actual = array == null ? field.toString() : path.array() + "/" + i + field;
                // /list/* 直接定位数组中的字符串，其余情况从当前元素定位父节点。
                var target = field.matches() ? new Target(array, Integer.toString(i), i)
                        : new Target(base.at(field.head()), field.last().getMatchingProperty(), field.last().getMatchingIndex());
                items.add(new TextCandidate(requestId + ":" + items.size(), actual, target.name(), text, path.template()));
                targets.add(target);
            }
        }
        return new JsonFieldBatch(root, List.copyOf(items), List.copyOf(targets));
    }

    /** 根、容器及所有值各计一次，属性名不单独计数。深度已由解析器限制。 */
    private static int count(JsonNode node, int remaining) throws IOException {
        if (--remaining < 0) throw new IOException("节点超限");
        for (var child : node) remaining = count(child, remaining);
        return remaining;
    }

    byte[] rebuild(JsonMapper mapper, ResponsePolicy policy, List<FieldProcessingResult> results, int limit)
            throws IOException {
        var texts = FieldResults.resolve(items, results, policy.failureMode());
        for (int i = 0; i < texts.size(); i++) {
            if (texts.get(i).length() > limit) throw new ProxyFailure(ProxyFailure.Error.RESPONSE_SIZE);
            targets.get(i).write(texts.get(i));
        }
        // 转义会增加输出字节数，写入时就拒绝越界，不能先构造任意大的结果再判断。
        var output = new ByteArrayOutputStream() {
            private void check(int length) {
                if (length > limit - count) throw new ProxyFailure(ProxyFailure.Error.RESPONSE_SIZE);
            }
            @Override public void write(byte[] bytes, int offset, int length) {
                check(length);
                super.write(bytes, offset, length);
            }
            @Override public void write(int b) {
                check(1);
                super.write(b);
            }
        };
        mapper.writeValue(output, root);
        return output.toByteArray();
    }
}
