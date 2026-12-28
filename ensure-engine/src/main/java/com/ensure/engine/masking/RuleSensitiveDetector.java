package com.ensure.engine.masking;

import com.ensure.contracts.*;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Pattern;

import static com.ensure.contracts.SensitiveType.*;

/** 仅做有界格式识别和明确的整字段识别，不推断自由文本中的姓名、机构或项目。 */
public final class RuleSensitiveDetector implements SensitiveDetector {
    static final int MAX_CHARS = 16_384;
    static final int MAX_ENTITIES = 128;
    private static final Pattern STUDENT = Pattern.compile("(?<![0-9])[0-9]{10}(?:[0-9]{2})?(?![0-9])");
    private static final Pattern MOBILE = Pattern.compile("(?<![0-9])1[3-9][0-9]{9}(?![0-9])");
    private static final Pattern CARD = Pattern.compile("(?<![0-9])[1-9][0-9]{16}[0-9Xx](?![0-9])");
    private static final Pattern MAIL = Pattern.compile(
            "(?<![a-zA-Z0-9._%+-])[a-zA-Z0-9._%+-]{1,64}@[a-zA-Z0-9-]{1,63}"
            + "(?:\\.[a-zA-Z0-9-]{1,63}){0,8}\\.[a-zA-Z]{2,24}(?![a-zA-Z0-9._-])");
    private static final int[] WEIGHTS = {7, 9, 10, 5, 8, 4, 2, 1, 6, 3, 7, 9, 10, 5, 8, 4, 2};
    private static final String CHECK = "10X98765432";

    static boolean valid(SensitiveType type, String value) {
        if (value == null || value.isBlank() || value.length() > MAX_CHARS) return false;
        return switch (type) {
            case STUDENT_ID -> STUDENT.matcher(value).matches();
            case PHONE -> MOBILE.matcher(value).matches();
            case EMAIL -> MAIL.matcher(value).matches() && !value.startsWith(".")
                    && !value.contains("..") && !value.contains(".@");
            case ID_CARD -> CARD.matcher(value).matches() && validCard(value);
            case PERSON, ORGANIZATION, PROJECT -> true;
            case UNKNOWN -> false;
        };
    }

    /** 校验日期、顺序码和 MOD 11-2 校验位，不查询户籍或核实真实身份。 */
    private static boolean validCard(String text) {
        try {
            int year = Integer.parseInt(text, 6, 10, 10);
            if (year < 1800 || text.startsWith("000", 14)) return false;
            var birth = LocalDate.of(year, Integer.parseInt(text, 10, 12, 10), Integer.parseInt(text, 12, 14, 10));
            if (birth.isAfter(LocalDate.now(java.time.ZoneOffset.UTC))) return false;
        } catch (DateTimeException invalid) {
            return false;
        }
        int sum = 0;
        for (int i = 0; i < WEIGHTS.length; i++) sum += (text.charAt(i) - '0') * WEIGHTS[i];
        return CHECK.charAt(sum % 11) == Character.toUpperCase(text.charAt(17));
    }

    @Override
    public Result detect(TextCandidate item, SensitiveType declaredType) {
        String text = item.originalText();
        if (text.length() > MAX_CHARS) return Result.INCOMPLETE;
        if (declaredType != null) {
            if (!valid(declaredType, text)) return Result.INCOMPLETE;
            return new Result(Status.COMPLETE, List.of(new SensitiveEntity(item.itemId() + ":0", item.itemId(), declaredType,
                    0, text.codePointCount(0, text.length()), DetectionSource.FIELD_RULE)));
        }
        var entities = new ArrayList<SensitiveEntity>();
        if (!scan(item, MAIL, EMAIL, entities) || !scan(item, MOBILE, PHONE, entities)
                || !scan(item, CARD, ID_CARD, entities)) return Result.INCOMPLETE;
        // 普通数字可能是订单号，仅在明确的学号字段中识别。
        if (item.fieldName().equalsIgnoreCase("studentId") || item.fieldName().equals("学号")) {
            if (!scan(item, STUDENT, STUDENT_ID, entities)) return Result.INCOMPLETE;
        }
        return new Result(Status.COMPLETE, entities);
    }

    private boolean scan(TextCandidate item, Pattern pattern, SensitiveType type, List<SensitiveEntity> out) {
        String text = item.originalText();
        var matches = pattern.matcher(text);
        int cursor = 0, offset = 0;
        while (matches.find()) {
            if (out.size() >= MAX_ENTITIES || !valid(type, matches.group())) return false;
            offset += text.codePointCount(cursor, matches.start());
            int end = offset + text.codePointCount(matches.start(), matches.end());
            out.add(new SensitiveEntity(item.itemId() + ":" + out.size(), item.itemId(), type,
                    offset, end, DetectionSource.REGEX));
            cursor = matches.end();
            offset = end;
        }
        return true;
    }
}
