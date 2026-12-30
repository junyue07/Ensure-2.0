package com.ensure.inference;

import com.ensure.inference.InferenceResult.*;
import java.util.*;

final class Context {
    static final String MARKER = "[E1][MASK][/E1]";

    /** 与 10B 的 G 输入校验一致，目标标记只允许一对，内部必须且只能是 MASK。 */
    static void verifyMarker(long[] ids) {
        int open = -1, close = -1;
        for (int i = 0; i < ids.length; i++) {
            if (ids[i] == 21128) {
                if (open != -1) throw new IllegalStateException("重复起始标记");
                open = i;
            } else if (ids[i] == 21129) {
                if (close != -1) throw new IllegalStateException("重复结束标记");
                close = i;
            }
        }
        if (open == -1 || close != open + 2 || ids[open + 1] != 103) {
            throw new IllegalStateException("目标名称隐藏失败");
        }
    }

    static String render(String text, int start, int end) {
        if (start < 0 || start >= end || text.contains("[E1]") || text.contains("[/E1]")) {
            throw new IllegalArgumentException("目标区间或标记冲突");
        }
        return text.substring(0, Tokens.utf16(text, start)) + MARKER + text.substring(Tokens.utf16(text, end));
    }

    static Entity classify(Entity e, List<String> labels, float[] logits) {
        int best = BioDecoder.argmax(logits);
        // 与 Python 一样根据 logits 判定状态。Softmax 只提供分数。
        var scores = new EnumMap<Disclosure, Double>(Disclosure.class);
        double total = 0;
        for (int i = 0; i < labels.size(); i++) {
            double value = Math.exp((double) logits[i] - logits[best]);
            scores.put(Disclosure.valueOf(labels.get(i)), value);
            total += value;
        }
        double sum = total;
        scores.replaceAll((k, v) -> v / sum);
        return new Entity(e.type(), e.start(), e.end(), e.surface(), Disclosure.valueOf(labels.get(best)), scores);
    }
}
