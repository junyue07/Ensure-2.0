package com.ensure.engine;

import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.*;
import java.util.*;

import static java.nio.charset.StandardCharsets.UTF_8;

/** 持有原始只读副本和一次性解析的检测视图。任何视图都不参与上游转发。 */
public final class SecurityRequestContext {
    public static final int MAX_BODY_BYTES = 1_048_576;
    private static final int MAX_METADATA = 16_384;
    private final String requestId;
    private final String clientIp;
    private final String method;
    private final String rawUri;
    private final String path;
    private final Map<String, List<String>> headers;
    private final Map<String, List<String>> queryParameters;
    private final String contentType;
    private final byte[] body;
    private final Optional<String> bodyText;

    public SecurityRequestContext(String requestId, String clientIp, String method, String rawUri,
                                  Map<String, List<String>> headers, byte[] body) {
        this.requestId = Objects.requireNonNull(requestId);
        this.clientIp = IpAddress.canonical(clientIp);
        this.method = Objects.requireNonNull(method);
        this.rawUri = rawUri;
        if (rawUri.length() > MAX_METADATA || body.length > MAX_BODY_BYTES) {
            throw new IllegalArgumentException("请求超过检测上限");
        }
        this.headers = immutableHeaders(headers);
        int query = rawUri.indexOf('?');
        path = decodedPath(rawUri);
        queryParameters = query < 0 ? Map.of() : parseQuery(rawUri.substring(query + 1));
        var types = this.headers.getOrDefault("content-type", List.of());
        if (types.size() > 1) throw new IllegalArgumentException("重复的 Content-Type");
        contentType = types.isEmpty() ? "" : types.getFirst();
        this.body = body.clone();
        bodyText = decodeBody(contentType, this.body);
    }

    /** 请求检测和响应路由使用相同的解码语义，路径中的加号保留原义。 */
    public static String decodedPath(String rawUri) {
        int query = rawUri.indexOf('?');
        String rawPath = query < 0 ? rawUri : rawUri.substring(0, query);
        return URLDecoder.decode(rawPath.replace("+", "%2B"), UTF_8);
    }

    private static Map<String, List<String>> immutableHeaders(Map<String, List<String>> source) {
        var copy = new LinkedHashMap<String, List<String>>();
        long length = 0;
        for (var entry : source.entrySet()) {
            length += entry.getKey().length() + 1;
            if (length > MAX_METADATA) throw new IllegalArgumentException("请求头超过检测上限");
            var list = copy.computeIfAbsent(entry.getKey().toLowerCase(Locale.ROOT), ignored -> new ArrayList<>());
            for (String value : entry.getValue()) {
                length += value.length() + 1;
                if (length > MAX_METADATA) throw new IllegalArgumentException("请求头超过检测上限");
                list.add(value);
            }
        }
        copy.replaceAll((name, values) -> List.copyOf(values));
        return Collections.unmodifiableMap(copy);
    }

    /** 先按原始分隔符切分，再解码一次，避免编码后的分隔符破坏重复参数。 */
    private static Map<String, List<String>> parseQuery(String query) {
        var params = new LinkedHashMap<String, List<String>>();
        int start = 0;
        while (start < query.length()) {
            int end = query.indexOf('&', start);
            if (end < 0) end = query.length();
            String pair = query.substring(start, end);
            if (!pair.isEmpty()) {
                int equals = pair.indexOf('=');
                String name = equals < 0 ? pair : pair.substring(0, equals);
                String value = equals < 0 ? "" : pair.substring(equals + 1);
                params.computeIfAbsent(URLDecoder.decode(name, UTF_8), ignored -> new ArrayList<>())
                        .add(URLDecoder.decode(value, UTF_8));
            }
            start = end + 1;
        }
        params.replaceAll((name, values) -> List.copyOf(values));
        return Collections.unmodifiableMap(params);
    }

    private static Optional<String> decodeBody(String type, byte[] bytes) {
        int semi = type.indexOf(';');
        String media = (semi < 0 ? type : type.substring(0, semi)).strip().toLowerCase(Locale.ROOT);
        boolean form = media.equals("application/x-www-form-urlencoded");
        if (!form && !media.equals("application/json") && !media.equals("text/plain")) return Optional.empty();
        Charset charset = UTF_8;
        boolean specified = false;
        while (semi >= 0) {
            int next = type.indexOf(';', semi + 1);
            String parameter = type.substring(semi + 1, next < 0 ? type.length() : next).strip();
            int equals = parameter.indexOf('=');
            if (equals >= 0 && parameter.substring(0, equals).strip().equalsIgnoreCase("charset")) {
                if (specified) throw new IllegalArgumentException("重复的 charset");
                specified = true;
                String name = parameter.substring(equals + 1).strip();
                if (name.length() >= 2 && name.startsWith("\"") && name.endsWith("\"")) {
                    name = name.substring(1, name.length() - 1);
                }
                charset = Charset.forName(name);
            }
            semi = next;
        }
        try {
            String text = charset.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
            if (form) text = URLDecoder.decode(text, charset);
            if (text.length() > MAX_BODY_BYTES) throw new IllegalArgumentException("检测文本过长");
            return Optional.of(text);
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("正文编码无效");
        }
    }

    public String requestId() { return requestId; }
    public String clientIp() { return clientIp; }
    public String method() { return method; }
    public String rawUri() { return rawUri; }
    public String path() { return path; }
    public Map<String, List<String>> headers() { return headers; }
    public Map<String, List<String>> queryParameters() { return queryParameters; }
    public String contentType() { return contentType; }
    public byte[] body() { return body.clone(); }
    public Optional<String> bodyText() { return bodyText; }
}
