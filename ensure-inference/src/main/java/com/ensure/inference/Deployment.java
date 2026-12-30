package com.ensure.inference;

import ai.onnxruntime.*;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import static com.ensure.inference.InferenceConfig.LENGTH;

record Deployment(Path directory, List<String> labels, boolean ner) {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final List<String> BIO = List.of("O", "B-PERSON", "I-PERSON", "B-ORGANIZATION",
            "I-ORGANIZATION", "B-PROJECT", "I-PROJECT");
    private static final List<String> STATES = Arrays.stream(InferenceResult.Disclosure.values()).map(Enum::name).toList();
    static final Set<String> INPUTS = Set.of("input_ids", "attention_mask", "token_type_ids");

    private static void expect(JsonNode node, String key, Object expected) throws IOException {
        if (!node.path(key).equals(JSON.valueToTree(expected))) throw new IOException("部署清单不匹配 " + key);
    }

    static JsonNode manifest(Path root) throws IOException {
        var doc = JSON.readTree(root.resolve("manifest.json").toFile());
        var c = doc.path("contract");
        expect(c, "version", "11A.1");
        expect(c, "seed", 42);
        expect(c, "opset", 17);
        expect(c, "max_length", LENGTH);
        expect(c, "preprocessing", "10C.1");
        expect(c, "postprocessing", "10C.1");
        expect(c, "offsets", "Unicode code points [start,end), original NER text or rendered context input");
        expect(c, "padding", "right, zero token_type_ids, no truncation, length includes CLS and SEP");
        expect(c, "decoding", "09C Viterbi sum of logits, ignore empty offsets, I-X follows B-X/I-X only, low ID wins ties");
        expect(c, "context_input", "10B G: replace only the selected PROJECT with [E1][MASK][/E1]");
        expect(c, "classification", "external softmax and argmax, low ID wins ties");
        var models = doc.path("models");
        if (models.size() != 2 || !models.has("ner") || !models.has("context")) throw new IOException("模型集合不完整");
        return models;
    }

    static void verifyFile(Path path, String hash) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("缺少 " + path.getFileName());
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(path), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            if (!HexFormat.of().formatHex(digest.digest()).equals(hash)) throw new IOException("摘要错误 " + path.getFileName());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static List<String> labels(JsonNode mapping, boolean ner) throws IOException {
        if (!mapping.equals(JSON.valueToTree(ner ? BIO : STATES))) throw new IOException("模型标签映射不匹配");
        return List.of(JSON.convertValue(mapping, String[].class));
    }

    static Deployment inspect(Path root, JsonNode models, boolean ner) throws IOException {
        String name = ner ? "ner" : "context";
        var dir = root.resolve(name);
        var spec = models.path(name);
        expect(spec, "experiment", ner ? "09B" : "10B-G");
        var files = spec.path("files");
        var names = new HashSet<>(List.of("model.onnx", "tokenizer.json", "tokenizer_config.json",
                "special_tokens_map.json", "vocab.txt", "labels.json"));
        if (!ner) names.add("added_tokens.json");
        if (files.size() != names.size() || !names.stream().allMatch(files::has)) throw new IOException("资源列表错误 " + name);
        for (String file : names) verifyFile(dir.resolve(file), files.get(file).asText());
        if (Files.size(dir.resolve("model.onnx")) != spec.path("bytes").asLong(-1)) throw new IOException("模型长度错误");
        var mapping = JSON.readTree(dir.resolve("labels.json").toFile());
        expect(spec, "labels", mapping);
        var labels = labels(mapping, ner);
        var fast = spec.path("tokenizer");
        int vocab = ner ? 21128 : 21130;
        expect(fast, "vocab_size", vocab);
        expect(fast, "embedding", List.of(vocab, 768));
        var ids = new HashMap<>(Map.of("[PAD]", 0, "[UNK]", 100, "[CLS]", 101, "[SEP]", 102, "[MASK]", 103));
        if (!ner) ids.putAll(Map.of("[E1]", 21128, "[/E1]", 21129));
        expect(fast, "special_tokens", ids);
        var sig = spec.path("signature");
        var input = Map.of("type", "tensor(int64)", "shape", List.of("batch_size", "sequence_length"));
        expect(sig, "inputs", Map.of("input_ids", input, "attention_mask", input, "token_type_ids", input));
        expect(sig, "outputs", Map.of("logits", Map.of("type", "tensor(float)", "shape",
                ner ? List.of("batch_size", "sequence_length", 7) : List.of("batch_size", 4))));
        return new Deployment(dir, labels, ner);
    }

    void validate(OrtSession session) throws OrtException, IOException {
        if (!session.getInputNames().equals(INPUTS) || !session.getOutputNames().equals(Set.of("logits"))) {
            throw new IOException("ONNX 输入输出名称错误");
        }
        for (var node : session.getInputInfo().values()) tensor(node, OnnxJavaType.INT64, -1, -1);
        tensor(session.getOutputInfo().get("logits"), OnnxJavaType.FLOAT,
                ner ? new long[]{-1, -1, 7} : new long[]{-1, 4});
    }

    private static void tensor(NodeInfo node, OnnxJavaType type, long... shape) throws IOException {
        if (!(node.getInfo() instanceof TensorInfo info) || info.type != type || !Arrays.equals(shape, info.getShape())) {
            throw new IOException("ONNX 张量类型或形状错误 " + node.getName());
        }
        var names = info.getDimensionNames();
        if (!"batch_size".equals(names[0]) || shape[1] == -1 && !"sequence_length".equals(names[1])) {
            throw new IOException("ONNX 动态维度不符");
        }
    }
}
