package com.ensure.inference;

import ai.onnxruntime.OrtException;
import com.ensure.contracts.SensitiveType;
import com.ensure.inference.InferenceResult.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import static com.ensure.inference.InferenceResult.Status.*;

public final class Inference implements AutoCloseable {
    private final InferenceConfig config;
    private final LocalModel ner;
    private final LocalModel context;
    private final BioDecoder decoder;
    private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock(true);
    private boolean closed;
    private final Map<String, Long> counters = new java.util.concurrent.ConcurrentHashMap<>();

    /** 固定阶段的累计值，不保留单次输入或预测。 */
    public Map<String, Long> timings() { return Map.copyOf(counters); }

    private void measure(String stage, long start) {
        counters.merge(stage, System.nanoTime() - start, Long::sum);
        counters.merge(stage + "Calls", 1L, Long::sum);
    }

    public Inference(InferenceConfig config) throws IOException, OrtException {
        this.config = Objects.requireNonNull(config);
        var root = config.models();
        var models = Deployment.manifest(root);
        var n = Deployment.inspect(root, models, true);
        var g = Deployment.inspect(root, models, false);
        decoder = new BioDecoder(n.labels());
        ner = LocalModel.open(n, config);
        try {
            context = LocalModel.open(g, config);
        } catch (IOException | OrtException | RuntimeException | Error failure) {
            try (ner) { throw failure; }
        }
    }

    public InferenceResult infer(String text) {
        return inferBatch(Collections.singletonList(text)).getFirst();
    }

    /** 单条非法或超长独立失败。整批超预算时不返回任何部分识别结果。 */
    public List<InferenceResult> inferBatch(List<String> texts) {
        return inferBatch(texts, () -> false);
    }

    /** 仅在本地调用的安全边界取消，已进入的原生调用必须等其返回。 */
    public List<InferenceResult> inferBatch(List<String> texts, BooleanSupplier expired) {
        if (texts == null) throw new IllegalArgumentException("批次不能为空");
        if (texts.size() > config.maxBatch()) return failed(texts.size(), LIMIT_EXCEEDED);
        if (texts.isEmpty()) return List.of();
        var lock = lifecycle.readLock();
        lock.lock();
        try {
            if (closed) return failed(texts.size(), UNAVAILABLE);
            return process(new ArrayList<>(texts), expired);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (OrtException | LinkageError e) {
            return failed(texts.size(), NATIVE_ERROR);
        } catch (RuntimeException e) {
            return failed(texts.size(), INFERENCE_FAILED);
        } finally {
            lock.unlock();
        }
    }

    private static List<InferenceResult> failed(int size, Status status) {
        return Collections.nCopies(size, new InferenceResult(status, List.of()));
    }

    static Status validate(String text) {
        if (text == null) return INVALID_INPUT;
        // 限制进入 JNI 之前的内存开销，避免巨量字符只编码为单个 UNK。
        if (text.length() > 16384) return TOO_LONG;
        if (text.isBlank() || text.contains("[E1]") || text.contains("[/E1]")) return INVALID_INPUT;
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            if (cp >= 0xd800 && cp <= 0xdfff) return INVALID_INPUT;
            i += Character.charCount(cp);
        }
        return OK;
    }

    private record Target(int row, int entity, Tokens tokens) {}

    private List<InferenceResult> process(List<String> texts, BooleanSupplier expired) throws OrtException {
        int size = texts.size();
        var results = new InferenceResult[size];
        var rows = new ArrayList<Integer>();
        var inputs = new ArrayList<Tokens>();
        for (int i = 0; i < size; i++) {
            var status = validate(texts.get(i));
            if (status == OK) {
                long start = System.nanoTime();
                var tokens = ner.encode(texts.get(i));
                measure("nerTokens", start);
                if (tokens.ids().length <= 2) {
                    status = INVALID_INPUT;
                } else if (tokens.ids().length <= InferenceConfig.LENGTH) {
                    rows.add(i);
                    inputs.add(tokens);
                    continue;
                } else {
                    status = TOO_LONG;
                }
            }
            results[i] = new InferenceResult(status, List.of());
        }
        if (inputs.isEmpty()) return List.of(results);
        int budget = config.maxTokens() - inputs.size() * Tokens.width(inputs);
        if (budget < 0) return failed(size, LIMIT_EXCEEDED);
        if (expired.getAsBoolean()) throw new CancellationException();
        long start = System.nanoTime();
        var logits = (float[][][]) ner.run(inputs);
        measure("ner", start);
        if (expired.getAsBoolean()) throw new CancellationException();
        var entities = new ArrayList<List<Entity>>(Collections.nCopies(size, null));
        var targets = new ArrayList<Target>();
        for (int i = 0; i < rows.size(); i++) {
            int row = rows.get(i);
            var offsets = inputs.get(i).offsets();
            String text = texts.get(row);
            start = System.nanoTime();
            var found = decoder.entities(text, decoder.decode(logits[i], offsets), offsets);
            measure("bio", start);
            entities.set(row, found);
            int first = targets.size();
            for (int j = 0; j < found.size(); j++) {
                var e = found.get(j);
                if (e.type() != SensitiveType.PROJECT) continue;
                if (targets.size() >= config.maxProjects()) return failed(size, LIMIT_EXCEEDED);
                start = System.nanoTime();
                var input = Context.render(text, e.start(), e.end());
                measure("render", start);
                start = System.nanoTime();
                var marked = context.encode(input);
                measure("contextTokens", start);
                Context.verifyMarker(marked.ids());
                if (marked.ids().length > InferenceConfig.LENGTH) {
                    targets.subList(first, targets.size()).clear();
                    results[row] = new InferenceResult(TOO_LONG, List.of());
                    break;
                }
                targets.add(new Target(row, j, marked));
            }
        }
        if (!targets.isEmpty()) {
            var marked = targets.stream().map(Target::tokens).toList();
            if (marked.size() * Tokens.width(marked) > budget) return failed(size, LIMIT_EXCEEDED);
            if (expired.getAsBoolean()) throw new CancellationException();
            start = System.nanoTime();
            var states = (float[][]) context.run(marked);
            measure("context", start);
            // 用批内原文序号和实体序号回填。重复名称绝不作为关联键。
            for (int i = 0; i < targets.size(); i++) {
                var t = targets.get(i);
                var list = entities.get(t.row());
                list.set(t.entity(), Context.classify(list.get(t.entity()), context.labels, states[i]));
            }
        }
        for (int row : rows) if (results[row] == null) results[row] = new InferenceResult(OK, entities.get(row));
        return List.of(results);
    }

    @Override public void close() throws OrtException {
        var lock = lifecycle.writeLock();
        lock.lock();
        try {
            if (closed) return;
            closed = true;
            try (ner; context) { }
        } finally {
            lock.unlock();
        }
    }
}
