package com.ensure.proxy.handler;

import com.ensure.proxy.exception.ProxyFailure;
import io.netty.buffer.ByteBuf;
import io.netty.handler.codec.http.HttpHeaders;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.util.List;

public final class HttpMessage {
    private static final List<String> HOP_HEADERS = List.of("Connection", "Keep-Alive", "Proxy-Connection",
            "Proxy-Authenticate", "Proxy-Authorization", "TE", "Trailer", "Transfer-Encoding", "Upgrade");

    private HttpMessage() {}

    /** Connection 可以列出任意多个仅在当前连接有效的扩展字段。 */
    public static HttpHeaders endToEnd(HttpHeaders source) {
        var copy = source.copy();
        for (String line : source.getAll("Connection")) {
            for (String name : line.split(",")) {
                if (!name.isBlank()) copy.remove(name.strip());
            }
        }
        HOP_HEADERS.forEach(copy::remove);
        return copy;
    }

    public static boolean identity(HttpHeaders headers) {
        return headers.getAll("Content-Encoding").stream().allMatch("identity"::equalsIgnoreCase);
    }

    public static boolean bodyless(String method, int status) {
        return method.equals("HEAD") || status == 204 || status == 205 || status == 304;
    }

    /** 每个入站块仅在回调内读取，由 Reactor Netty 自动释放；异步链只持有堆内字节。 */
    public static Mono<byte[]> read(Flux<ByteBuf> inbound, int limit, ProxyFailure.Error overflow) {
        return inbound.collect(() -> new ByteArrayOutputStream(Math.min(8192, limit)), (bytes, chunk) -> {
            int size = chunk.readableBytes();
            if (size > limit - bytes.size()) throw new ProxyFailure(overflow);
            if (chunk.hasArray()) {
                bytes.write(chunk.array(), chunk.arrayOffset() + chunk.readerIndex(), size);
            } else {
                byte[] data = new byte[size];
                chunk.getBytes(chunk.readerIndex(), data);
                bytes.writeBytes(data);
            }
        }).map(ByteArrayOutputStream::toByteArray);
    }
}
