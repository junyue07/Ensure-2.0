package com.ensure.inference;

import com.ensure.contracts.SensitiveType;
import com.ensure.inference.InferenceResult.*;
import com.fasterxml.jackson.databind.*;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.*;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ParityIT {
    private static final Path ROOT = Path.of("..");
    private static final ObjectMapper JSON = new ObjectMapper();
    private LocalModel ner, context;
    private BioDecoder decoder;
    private Inference pipeline;
    private String id;

    @BeforeAll void open() throws Exception {
        var dir = ROOT.resolve("models");
        var cfg = new InferenceConfig(dir);
        var manifest = Deployment.manifest(dir);
        ner = LocalModel.open(Deployment.inspect(dir, manifest, true), cfg);
        context = LocalModel.open(Deployment.inspect(dir, manifest, false), cfg);
        decoder = new BioDecoder(ner.labels);
        pipeline = new Inference(cfg);
    }

    @AfterAll void close() throws Exception {
        try (var n = ner; var g = context; var engine = pipeline) { }
    }

    private class Errors {
        double sum, max;
        int count;
        void compare(double actual, JsonNode reference, String step) {
            assertTrue(reference.isNumber(), id + step);
            double expected = reference.asDouble();
            double delta = Math.abs(actual - expected);
            assertTrue(delta <= 1e-4 + 1e-4 * Math.abs(expected), id + step + " delta=" + delta);
            sum += delta;
            max = Math.max(max, delta);
            count++;
        }
        void compare(float[] values, JsonNode ref, String stage) {
            assertEquals(values.length, ref.size(), id + stage);
            for (int i = 0; i < values.length; i++) compare(values[i], ref.get(i), stage);
        }
        @Override public String toString() {
            return String.format(Locale.ROOT, "%d max=%.6g mean=%.6g", count, max, sum / count);
        }
    }

    private class Stats {
        final Errors nerLogits = new Errors(), gLogits = new Errors(), scores = new Errors();
        int tokens, entities, projects, manual, correct, span, joint;
    }

    @Test void fixtures() throws Exception {
        verify("ml/tests/fixtures/java-parity.json",14,0);
    }

    @Test void development() throws Exception {
        verify("ml/runs/onnx-11b/dev-reference.json",94,72);
    }

    private void verify(String path, int count, int manual) throws Exception {
        var reference = JSON.readTree(ROOT.resolve(path).toFile());
        var manifest = Deployment.manifest(ROOT.resolve("models"));
        for (String key : List.of("ner","context")) {
            assertEquals(manifest.get(key).get("files").get("model.onnx"), reference.get("models").get(key));
        }
        var cases = reference.get("cases");
        assertEquals(count, cases.size());
        var stats = new Stats();
        var ids = new HashSet<String>();
        for (var c : cases) {
            id = c.get("id").asText() + " ";
            assertTrue(ids.add(id));
            verifyCase(c, stats);
        }
        assertEquals(manual, stats.manual);
        System.out.printf("cases=%d tokens=%d entities=%d projects=%d NER[%s] G[%s] scores[%s]%n",
                count, stats.tokens, stats.entities, stats.projects, stats.nerLogits, stats.gLogits, stats.scores);
        if (manual > 0) {
            double denominator = stats.projects + manual;
            System.out.printf("manual=%d/%d span=%d F1=%.6f joint=%d/%d/%d F1=%.6f%n",
                    stats.correct, manual, stats.span, 2*stats.span/denominator, stats.joint,
                    stats.projects-stats.joint, manual-stats.joint, 2*stats.joint/denominator);
        }
    }

    private void inputs(String text, List<Tokens> batch, int row, JsonNode ref) {
        Tokens t = batch.get(row);
        int width = Tokens.width(batch);
        assertEquals(width, ref.get("tokens").size(), id + "width");
        for (int i = 0; i < width; i++) {
            boolean pad = i >= t.ids().length;
            String token = pad ? "[PAD]" : t.tokens()[i];
            assertTrue(token.equals(ref.get("tokens").get(i).asText()), id + "token " + i);
            int[] span = pad ? new int[2] : t.offsets()[i];
            for (int j = 0; j < 2; j++) {
                assertEquals(ref.get("offset_mapping").get(i).get(j).intValue(),span[j],id + "code point " + i);
                assertEquals(ref.get("utf16_offsets").get(i).get(j).intValue(),Tokens.utf16(text,span[j]),id + "UTF16 " + i);
            }
        }
        tensor(ref, "input_ids", Tokens.pad(batch, Tokens::ids)[row]);
        tensor(ref, "attention_mask", Tokens.pad(batch, Tokens::attention)[row]);
        tensor(ref, "token_type_ids", Tokens.pad(batch, Tokens::types)[row]);
    }

    private void tensor(JsonNode ref, String name, long[] values) {
        assertArrayEquals(JSON.convertValue(ref.get(name), long[].class), values, id + name);
    }

    private void verifyCase(JsonNode c, Stats s) throws Exception {
        var ref = c.get("ner");
        String text = ref.get("text").asText();
        var t = ner.encode(text);
        inputs(text, List.of(t), 0, ref);
        var logits = ((float[][][]) ner.run(List.of(t)))[0];
        var path = decoder.decode(logits, t.offsets());
        for (int i = 0; i < path.length; i++) {
            s.nerLogits.compare(logits[i], ref.get("logits").get(i), "NER logits " + i);
            assertEquals(ref.get("argmax_bio").get(i).asText(), ner.labels.get(BioDecoder.argmax(logits[i])), id + "argmax");
            assertEquals(ref.get("constrained_bio").get(i).asText(), ner.labels.get(path[i]), id + "BIO");
            if (t.offsets()[i][1] > 0) s.tokens++;
        }
        var found = decoder.entities(text, path, t.offsets());
        assertEquals(c.get("entities").size(), found.size(), id + "NER count");
        s.entities += found.size();
        var marked = new ArrayList<Tokens>();
        for (int i = 0; i < found.size(); i++) {
            var e = found.get(i);
            var target = c.get("entities").get(i);
            assertEquals(target.get("type").asText(), e.type().name(), id + "type");
            assertEquals(target.get("start").intValue(), e.start(), id + "start");
            assertEquals(target.get("end").intValue(), e.end(), id + "end");
            assertEquals(target.get("utf16_start").intValue(), Tokens.utf16(text,e.start()), id + "UTF16 start");
            assertEquals(target.get("utf16_end").intValue(), Tokens.utf16(text,e.end()), id + "UTF16 end");
            assertTrue(target.get("surface").asText().equals(e.surface()), id + "surface");
            if (e.type() == SensitiveType.PROJECT) {
                var g = c.get("context").get(marked.size());
                assertEquals(g.get("entity_index").intValue(), i, id + "association");
                var rendered = Context.render(text, e.start(), e.end());
                assertTrue(rendered.equals(g.get("text").asText()), id + "G input");
                marked.add(context.encode(rendered));
                s.projects++;
            }
        }
        assertEquals(c.get("context").size(), marked.size(), id + "targets");
        if (!marked.isEmpty()) {
            for (int i = 0; i < marked.size(); i++) {
                var g = c.get("context").get(i);
                inputs(g.get("text").asText(), marked, i, g);
            }
            var outputs = (float[][]) context.run(marked);
            for (int i = 0; i < marked.size(); i++) {
                var g = c.get("context").get(i);
                s.gLogits.compare(outputs[i], g.get("logits"), "G logits");
                int j = g.get("entity_index").intValue();
                var result = Context.classify(found.get(j), context.labels, outputs[i]);
                found.set(j, result);
                var entity = c.get("entities").get(j);
                assertEquals(g.get("disclosure"), entity.get("disclosure"), id + "reference state");
                checkState(result, entity);
                for (Disclosure d : Disclosure.values()) {
                    s.scores.compare(result.scores().get(d), g.get("scores").get(d.ordinal()), "softmax");
                }
            }
        }
        // 公开接口只接收原文。人工边界仅在完整级联比较结束后用于独立评价。
        var actual = pipeline.infer(text);
        assertEquals(Status.OK, actual.status(), id);
        assertEquals(found, actual.entities(), id + "joint");
        if (!c.path("manual").isEmpty()) manual(c.get("manual"), text, actual.entities(), s);
    }

    private void checkState(Entity result, JsonNode ref) {
        assertEquals(ref.get("disclosure").asText(), result.disclosure().name(), id + "state");
        for (var d : Disclosure.values()) {
            double value = ref.get("scores").get(d.name()).doubleValue();
            assertEquals(value, result.scores().get(d), 1e-4 + 1e-4 * Math.abs(value), id + "score");
        }
    }

    private void manual(JsonNode gold, String text, List<Entity> predicted, Stats s) throws Exception {
        var inputs = new ArrayList<Tokens>();
        for (var e : gold) inputs.add(context.encode(Context.render(text, e.get("start").intValue(), e.get("end").intValue())));
        var logits = (float[][]) context.run(inputs);
        for (int i = 0; i < gold.size(); i++) {
            var g = gold.get(i);
            int a = g.get("start").intValue(), b = g.get("end").intValue();
            var raw = new Entity(SensitiveType.PROJECT,a,b,text.substring(Tokens.utf16(text,a),Tokens.utf16(text,b)),null,null);
            var state = Context.classify(raw, context.labels, logits[i]);
            checkState(state, g);
            s.manual++;
            String truth = g.get("expected").asText();
            if (state.disclosure().name().equals(truth)) s.correct++;
            for (var e : predicted) {
                if (e.type() == SensitiveType.PROJECT && e.start() == a && e.end() == b) {
                    s.span++;
                    if (e.disclosure().name().equals(truth)) s.joint++;
                }
            }
        }
    }
}
