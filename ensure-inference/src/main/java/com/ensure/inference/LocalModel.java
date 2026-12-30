package com.ensure.inference;

import ai.djl.huggingface.tokenizers.HuggingFaceTokenizer;
import ai.onnxruntime.*;
import java.io.IOException;
import java.util.*;

/** 每张图独占一个分词器和会话。OrtEnvironment 是进程级单例。 */
final class LocalModel implements AutoCloseable {
    private final OrtEnvironment env;
    private final OrtSession.SessionOptions options;
    private final OrtSession session;
    private final HuggingFaceTokenizer tokenizer;
    final List<String> labels;

    private LocalModel(Deployment spec, OrtEnvironment env, OrtSession.SessionOptions options,
                       OrtSession session, HuggingFaceTokenizer tokenizer) {
        this.env = env;
        this.options = options;
        this.session = session;
        this.tokenizer = tokenizer;
        this.labels = spec.labels();
    }

    static LocalModel open(Deployment spec, InferenceConfig config) throws IOException, OrtException {
        var env = OrtEnvironment.getEnvironment();
        var options = new OrtSession.SessionOptions();
        OrtSession session = null;
        HuggingFaceTokenizer tokenizer = null;
        try {
            options.setIntraOpNumThreads(config.intraOpThreads());
            options.setInterOpNumThreads(config.interOpThreads());
            options.setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL);
            session = env.createSession(spec.directory().resolve("model.onnx").toString(), options);
            spec.validate(session);
            tokenizer = HuggingFaceTokenizer.newInstance(spec.directory().resolve("tokenizer.json"),
                    Map.of("truncation", "false", "padding", "false"));
            var model = new LocalModel(spec, env, options, session, tokenizer);
            model.probe(spec.ner());
            return model;
        } catch (IOException | OrtException | RuntimeException | Error failure) {
            try (options; OrtSession s = session; HuggingFaceTokenizer t = tokenizer) {
                throw failure;
            }
        }
    }

    private void probe(boolean ner) throws IOException, OrtException {
        var sample = encode("甲🧭乙");
        if (!Arrays.deepEquals(sample.offsets(), new int[][]{{0,0},{0,1},{1,2},{2,3},{0,0}})
                || !Arrays.equals(encode("[PAD][UNK][MASK]").ids(), new long[]{101,0,100,103,102})
                || encode("甲".repeat(129)).ids().length != 131) {
            throw new IOException("分词器偏移、截断设置或特殊标记错误");
        }
        if (ner) {
            run(List.of(sample));
        } else {
            var marker = encode(Context.MARKER);
            if (!Arrays.equals(marker.ids(), new long[]{101,21128,103,21129,102})) {
                throw new IOException("G 目标标记错误");
            }
            run(List.of(marker));
        }
    }

    synchronized Tokens encode(String text) {
        return Tokens.from(text, tokenizer.encode(text, true, false));
    }

    Object run(List<Tokens> batch) throws OrtException {
        try (var ids = OnnxTensor.createTensor(env, Tokens.pad(batch, Tokens::ids));
             var attention = OnnxTensor.createTensor(env, Tokens.pad(batch, Tokens::attention));
             var types = OnnxTensor.createTensor(env, Tokens.pad(batch, Tokens::types));
             var result = session.run(Map.of("input_ids", ids, "attention_mask", attention, "token_type_ids", types))) {
            // getValue 将数据复制到 Java 数组。输出张量由 Result 一次性释放。
            return result.get(0).getValue();
        }
    }

    @Override public void close() throws OrtException {
        // SessionOptions 的生存期必须覆盖整个 Session。
        try (options; session; tokenizer) { }
    }
}
