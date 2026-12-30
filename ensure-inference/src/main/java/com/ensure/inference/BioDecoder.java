package com.ensure.inference;

import com.ensure.contracts.SensitiveType;
import com.ensure.inference.InferenceResult.Entity;
import java.util.*;

final class BioDecoder {
    private final List<String> labels;
    private final boolean[][] legal;

    BioDecoder(List<String> labels) {
        this.labels = List.copyOf(labels);
        legal = new boolean[labels.size()][labels.size()];
        for (int i = 0; i < labels.size(); i++) {
            for (int j = 0; j < labels.size(); j++) {
                var label = labels.get(j);
                legal[i][j] = !label.startsWith("I-")
                        || i > 0 && labels.get(i).substring(2).equals(label.substring(2));
            }
        }
    }

    static int argmax(float[] values) {
        int best = 0;
        for (int i = 0; i < values.length; i++) {
            if (!Float.isFinite(values[i])) throw new IllegalStateException("非有限模型输出");
            if (values[i] > values[best]) best = i;
        }
        return best;
    }

    /** 09C 只累计有效位置的原始 logits，按编号递增扫描，严格大于才更新。 */
    int[] decode(float[][] logits, int[][] offsets) {
        int length = offsets.length, size = labels.size();
        int[] path = new int[length];
        int[][] parents = new int[length][size];
        double[] scores = null;
        for (int i = 0; i < length; i++) {
            if (offsets[i][0] == offsets[i][1]) continue;
            double[] next = new double[size];
            for (int y = 0; y < size; y++) {
                if (!Float.isFinite(logits[i][y])) throw new IllegalStateException("非有限 NER 输出");
                if (scores == null) {
                    next[y] = labels.get(y).startsWith("I-") ? Double.NEGATIVE_INFINITY : logits[i][y];
                    continue;
                }
                double best = Double.NEGATIVE_INFINITY;
                for (int x = 0; x < size; x++) {
                    if (legal[x][y] && scores[x] > best) {
                        best = scores[x];
                        parents[i][y] = x;
                    }
                }
                next[y] = best + logits[i][y];
            }
            scores = next;
        }
        if (scores == null) return path;
        int state = 0;
        for (int i = 1; i < size; i++) if (scores[i] > scores[state]) state = i;
        for (int i = length - 1; i >= 0; i--) {
            if (offsets[i][0] == offsets[i][1]) continue;
            path[i] = state;
            state = parents[i][state];
        }
        return path;
    }

    List<Entity> entities(String text, int[] path, int[][] offsets) {
        var result = new ArrayList<Entity>();
        int start = -1, end = 0;
        SensitiveType active = null;
        for (int i = 0; i <= path.length; i++) {
            if (i < path.length && offsets[i][0] == offsets[i][1]) continue;
            var label = i == path.length ? "O" : labels.get(path[i]);
            if (!label.startsWith("I-") && active != null) {
                String surface = text.substring(Tokens.utf16(text, start), Tokens.utf16(text, end));
                result.add(new Entity(active, start, end, surface, null, null));
                active = null;
            }
            if (label.equals("O")) continue;
            var type = SensitiveType.valueOf(label.substring(2));
            if (label.startsWith("B-")) {
                start = offsets[i][0];
                active = type;
            }
            if (active != type || offsets[i][0] < end || offsets[i][1] <= offsets[i][0]) {
                throw new IllegalStateException("实体区间或转移非法");
            }
            end = offsets[i][1];
        }
        return result;
    }
}
