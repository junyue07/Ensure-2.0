package com.ensure.proxy.context;

import io.netty.handler.codec.http.DefaultHttpHeaders;
import io.netty.handler.codec.http.HttpHeaders;

import java.nio.charset.StandardCharsets;

public record ProxyResponse(int status, HttpHeaders headers, byte[] body, boolean localError) {
    public ProxyResponse(int status, HttpHeaders headers, byte[] body) {
        this(status, headers, body, false);
    }

    public static ProxyResponse text(int status, String text) {
        return new ProxyResponse(status, new DefaultHttpHeaders().set("Content-Type", "text/plain; charset=utf-8"),
                text.getBytes(StandardCharsets.UTF_8));
    }

    /** 替换正文后原有校验值不再有效，实际长度由最终写出步骤重算。 */
    public ProxyResponse withBody(byte[] replacement) {
        var updated = headers.copy();
        updated.remove("ETag").remove("Content-MD5").remove("Digest").remove("Content-Digest")
                .remove("Repr-Digest").remove("Last-Modified").remove("Content-Length")
                .remove("Transfer-Encoding").remove("Content-Range").remove("Accept-Ranges");
        return new ProxyResponse(status, updated, replacement);
    }
}
