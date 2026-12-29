package com.ensure.proxy.config;

import com.fasterxml.jackson.core.JsonPointer;
import java.util.ArrayList;
import java.util.List;

/** 配置扩展仅允许单个数组通配段。展开后交给下游的路径始终是标准 JSON Pointer。 */
public record ProtectionPath(String template, JsonPointer array, JsonPointer field) {
    public static ProtectionPath compile(String path) {
        if (!path.startsWith("/") || path.length() > 1024) throw invalid();
        StringBuilder part = new StringBuilder();
        JsonPointer prefix = null;
        for (String token : path.substring(1).split("/", -1)) {
            if (token.equals("*")) {
                if (prefix != null) throw invalid();
                prefix = JsonPointer.compile(part.toString());
                part.setLength(0);
            } else if (token.equals("~2")) {
                // 只有完整的 ~2 段表示名为 * 的属性。~02 仍表示字面量 ~2。
                part.append("/*");
            } else {
                for (int i = 0; i < token.length(); i++) {
                    if (token.charAt(i) == '~' && (++i == token.length() || "01".indexOf(token.charAt(i)) < 0)) {
                        throw invalid();
                    }
                }
                part.append('/').append(token);
            }
        }
        return new ProtectionPath(path, prefix, JsonPointer.compile(part.toString()));
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("response.routes 需要合法的非根指针，每条路径至多一个数组通配段");
    }

    /** 配置加载时排除能展开到同一字段的路径，包括两个不同位置的通配段。 */
    static void validate(List<String> paths) {
        var previous = new ArrayList<String[]>();
        for (String path : paths) {
            compile(path);
            var parts = path.substring(1).split("/", -1);
            for (var other : previous) {
                if (overlaps(parts, other)) throw new IllegalArgumentException("response.routes 字段路径重复或重叠");
            }
            previous.add(parts);
        }
    }

    private static boolean overlaps(String[] left, String[] right) {
        if (left.length != right.length) return false;
        for (int i = 0; i < left.length; i++) {
            if (left[i].equals(right[i])) continue;
            if (left[i].equals("*") && isIndex(right[i])) continue;
            if (right[i].equals("*") && isIndex(left[i])) continue;
            return false;
        }
        return true;
    }

    private static boolean isIndex(String token) {
        return !token.isEmpty() && token.length() <= 10 && (token.length() == 1 || token.charAt(0) != '0')
                && token.chars().allMatch(c -> c >= '0' && c <= '9');
    }
}
