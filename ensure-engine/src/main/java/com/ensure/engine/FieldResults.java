package com.ensure.engine;

import com.ensure.contracts.FieldProcessingResult;
import com.ensure.contracts.TextCandidate;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

public final class FieldResults {
    public enum FailureMode { ERROR, HIDE }
    public static final String HIDDEN = "[已隐藏]";

    private FieldResults() {}

    /** 按候选顺序返回最终文本。整批核对完成之前不写回任何字段。 */
    public static List<String> resolve(List<TextCandidate> items, List<FieldProcessingResult> results,
                                       FailureMode failureMode) {
        if (results.size() != items.size()) throw new IllegalArgumentException("结果数量不符");
        var byId = new HashMap<String, FieldProcessingResult>();
        for (var result : results) {
            if (byId.putIfAbsent(result.itemId(), result) != null) {
                throw new IllegalArgumentException("重复的字段结果");
            }
        }
        var texts = new ArrayList<String>(items.size());
        for (var item : items) {
            var result = byId.remove(item.itemId());
            if (result == null) throw new IllegalArgumentException("字段结果缺失或编号未知");
            texts.add(switch (result.processingStatus()) {
                case KEEP -> item.originalText();
                case REPLACE -> result.processedText();
                case HIDE -> HIDDEN;
                case FAILED -> {
                    if (failureMode != FailureMode.HIDE) throw new IllegalStateException("字段处理失败");
                    yield HIDDEN;
                }
            });
        }
        return List.copyOf(texts);
    }
}
