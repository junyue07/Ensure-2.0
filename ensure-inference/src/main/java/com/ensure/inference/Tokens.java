package com.ensure.inference;

import ai.djl.huggingface.tokenizers.Encoding;
import java.util.*;

/** DJL 0.42 返回码点区间，自动加入的特殊位置返回 null。 */
record Tokens(long[] ids, long[] attention, long[] types, String[] tokens, int[][] offsets) {
    static Tokens from(String text, Encoding encoding) {
        var spans = encoding.getCharTokenSpans();
        int length = text.codePointCount(0, text.length());
        int[][] offsets = new int[spans.length][2];
        for (int i = 0; i < spans.length; i++) {
            var span = spans[i];
            if (span == null) {
                if (encoding.getSpecialTokenMask()[i] == 0) throw new IllegalStateException("正文偏移缺失");
                continue;
            }
            if (span.getStart() < 0 || span.getEnd() <= span.getStart() || span.getEnd() > length) {
                throw new IllegalStateException("分词偏移非法");
            }
            offsets[i][0] = span.getStart();
            offsets[i][1] = span.getEnd();
        }
        return new Tokens(encoding.getIds(), encoding.getAttentionMask(), encoding.getTypeIds(),
                encoding.getTokens(), offsets);
    }

    static int utf16(String text, int point) {
        return text.offsetByCodePoints(0, point);
    }

    static int width(List<Tokens> batch) {
        return batch.stream().mapToInt(t -> t.ids.length).max().orElseThrow();
    }

    /** 仅在前向时动态右补零，实体解码只遍历原始偏移数组。 */
    static long[][] pad(List<Tokens> batch, java.util.function.Function<Tokens, long[]> field) {
        int width = width(batch);
        return batch.stream().map(t -> Arrays.copyOf(field.apply(t), width)).toArray(long[][]::new);
    }
}
