package com.ensure.proxy.ai;

import com.ensure.contracts.*;
import com.ensure.engine.masking.SensitiveDetector.Result;
import com.ensure.engine.masking.SensitiveDetector.Status;
import com.ensure.inference.*;
import com.ensure.proxy.config.AiConfig;
import java.nio.file.Path;
import java.util.*;
import java.util.function.BooleanSupplier;

/** 仅在显式启用时加载这个类，普通代理包不需要任何原生推理依赖。 */
public final class OnnxBackend implements AiDispatcher.Backend {
    private final Inference model;

    @Override public Map<String, Long> timings() { return model.timings(); }

    public OnnxBackend(AiConfig config) throws Exception {
        model = new Inference(new InferenceConfig(Path.of(config.modelDirectory()), config.intraOpThreads(),
                config.interOpThreads(), config.maxBatchSize(), config.maxProjects(), config.maxTokens()));
    }

    @Override public List<Result> infer(List<TextCandidate> items) {
        return infer(items, () -> false);
    }

    @Override public List<Result> infer(List<TextCandidate> items, BooleanSupplier expired) {
        var predictions = model.inferBatch(items.stream().map(TextCandidate::originalText).toList(), expired);
        if (items.size() != predictions.size()) return List.of();
        var results = new ArrayList<Result>();
        for (int i = 0; i < items.size(); i++) results.add(convert(items.get(i), predictions.get(i)));
        return results;
    }

    static Result convert(TextCandidate item, InferenceResult prediction) {
        if (prediction.status() != InferenceResult.Status.OK) {
            return new Result(Status.valueOf(prediction.status().name()), List.of());
        }
        var entities = new ArrayList<SensitiveEntity>();
        String text = item.originalText();
        try {
            for (var e : prediction.entities()) {
                if (e.start() < 0 || e.start() >= e.end() || !text.substring(text.offsetByCodePoints(0, e.start()),
                        text.offsetByCodePoints(0, e.end())).equals(e.surface()) || e.surface().isBlank()) {
                    throw new IllegalArgumentException();
                }
                ProjectContext project = null;
                if (e.type() == SensitiveType.PROJECT) {
                    var scores = new EnumMap<ProjectContext.State, Double>(ProjectContext.State.class);
                    e.scores().forEach((state, score) -> scores.put(ProjectContext.State.valueOf(state.name()), score));
                    project = new ProjectContext(ProjectContext.State.valueOf(e.disclosure().name()), scores);
                } else if ((e.type() != SensitiveType.PERSON && e.type() != SensitiveType.ORGANIZATION)
                        || e.scores() != null || e.disclosure() != null) {
                    throw new IllegalArgumentException();
                }
                entities.add(new SensitiveEntity(item.itemId() + ":ner:" + entities.size(), item.itemId(), e.type(),
                        e.start(), e.end(), DetectionSource.NER, project));
            }
            return new Result(Status.COMPLETE, entities);
        } catch (RuntimeException invalid) {
            return new Result(Status.INVALID_ENTITY, List.of());
        }
    }

    @Override public void close() throws Exception { model.close(); }
}
