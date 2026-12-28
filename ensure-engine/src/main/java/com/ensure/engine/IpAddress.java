package com.ensure.engine;

import java.util.regex.Pattern;

final class IpAddress {
    private static final Pattern DOT = Pattern.compile("\\.");
    private IpAddress() {}

    static String canonical(String ip) {
        if (ip.length() > 45) throw new IllegalArgumentException("IP 地址过长");
        if (ip.contains(":")) {
            if (ip.contains("%") || !ip.chars().allMatch(c -> Character.digit(c, 16) >= 0 || c == ':' || c == '.')) {
                throw new IllegalArgumentException("非法 IPv6 地址");
            }
            // 仅接受方括号内的 IPv6 数值字面量，避免主机名解析，统一缩写和展开写法。
            try {
                return java.net.InetAddress.getByName("[" + ip + "]").getHostAddress();
            } catch (java.net.UnknownHostException e) {
                throw new IllegalArgumentException("非法 IPv6 地址");
            }
        }
        var parts = DOT.split(ip, -1);
        if (parts.length != 4) throw new IllegalArgumentException("非法 IPv4 地址");
        for (var part : parts) {
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.startsWith("0"))
                    || !part.chars().allMatch(c -> c >= '0' && c <= '9') || Integer.parseInt(part) > 255) {
                throw new IllegalArgumentException("非法 IPv4 地址");
            }
        }
        return ip;
    }
}
