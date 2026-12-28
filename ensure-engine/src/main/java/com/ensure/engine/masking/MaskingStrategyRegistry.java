package com.ensure.engine.masking;

import com.ensure.contracts.MaskAction;
import com.ensure.contracts.SensitiveType;

import java.util.Map;
import java.util.regex.Pattern;

import static com.ensure.contracts.MaskAction.*;
import static com.ensure.contracts.SensitiveType.*;
import static com.ensure.engine.FieldResults.HIDDEN;

/** 策略名只映射到预置 Java 函数，不能从配置加载脚本或类。 */
public final class MaskingStrategyRegistry {
    private record Entry(SensitiveType type, MaskAction action, MaskingStrategy strategy) {}
    private static final Pattern NAME = Pattern.compile("[\\p{L}\\p{M}·]{2,64}");
    private static final Map<String, Entry> ENTRIES = Map.of(
            "student", new Entry(STUDENT_ID, PARTIAL, text -> edges(text, 2, 2)),
            "phone", new Entry(PHONE, PARTIAL, text -> edges(text, 3, 4)),
            "email", new Entry(EMAIL, PARTIAL, text -> {
                int at = text.indexOf('@');
                return (at <= 1 ? "***" : text.substring(0, 1) + "***") + text.substring(at);
            }),
            "person", new Entry(PERSON, PARTIAL, text ->
                    NAME.matcher(text).matches() ? edges(text, 1, 0) : HIDDEN),
            "card", new Entry(ID_CARD, PARTIAL, text -> edges(text, 0, 2)),
            "card-last4", new Entry(ID_CARD, PARTIAL, text -> edges(text, 0, 4)),
            "project", new Entry(PROJECT, REPLACE, text -> "[科研项目]"),
            "organization", new Entry(ORGANIZATION, REPLACE, text -> "[科研机构]"),
            "hide", new Entry(null, HIDE, text -> HIDDEN),
            "keep", new Entry(null, KEEP, text -> text));

    private MaskingStrategyRegistry() {}

    public static boolean supports(String id, SensitiveType type, MaskAction action) {
        var entry = id == null ? null : ENTRIES.get(id);
        return entry != null && entry.action == action && (entry.type == null || entry.type == type);
    }

    public static String apply(String id, SensitiveType type, MaskAction action, String original) {
        if (type == null || !supports(id, type, action) || !RuleSensitiveDetector.valid(type, original)) {
            return HIDDEN;
        }
        return ENTRIES.get(id).strategy.mask(original);
    }

    private static String edges(String text, int left, int right) {
        int size = text.codePointCount(0, text.length());
        if (size <= left + right) return HIDDEN;
        return text.substring(0, text.offsetByCodePoints(0, left)) + "*".repeat(size - left - right)
                + text.substring(text.offsetByCodePoints(0, size - right));
    }
}
