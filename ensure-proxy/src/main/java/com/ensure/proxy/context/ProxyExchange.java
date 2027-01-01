package com.ensure.proxy.context;

import io.netty.handler.codec.http.HttpHeaders;
import reactor.netty.http.server.HttpServerRequest;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** 一个请求独占一个上下文，过滤器切换线程后仍显式传递同一对象。 */
public final class ProxyExchange {
    public final String requestId = UUID.randomUUID().toString();
    public final com.ensure.proxy.audit.RequestTrail trail=new com.ensure.proxy.audit.RequestTrail();
    public final long startNanos = System.nanoTime();
    public final String siteId;
    public final com.ensure.proxy.config.RuleReloadService.Snapshot snapshot;
    public final String clientIp;
    public final String method;
    public final String rawUri;
    public final HttpHeaders requestHeaders;
    public final String upstreamAddress;
    public final Map<String, Object> attributes = new ConcurrentHashMap<>();
    public volatile int responseStatus;
    public enum Outcome { PASS, BLOCK, ALERT, LIMITED, BANNED }
    public volatile Outcome outcome = Outcome.PASS;
    public volatile boolean fallback;
    public int partial, replaced, hidden;
    private volatile com.ensure.contracts.RequestIdentity identity;

    public void authenticate(com.ensure.contracts.RequestIdentity verified) {
        if (identity != null) throw new IllegalStateException("身份不可重复绑定");
        identity = java.util.Objects.requireNonNull(verified);
    }

    public com.ensure.contracts.RequestIdentity identity() { return identity; }

    public ProxyExchange(HttpServerRequest request, String origin) {
        this(request,origin,"single",null);
    }

    public ProxyExchange(HttpServerRequest request, String origin, String siteId,
                         com.ensure.proxy.config.RuleReloadService.Snapshot snapshot) {
        this.siteId=siteId;
        this.snapshot=snapshot;
        var remote = request.remoteAddress();
        clientIp = remote == null ? "-" : remote.getAddress().getHostAddress();
        method = request.method().name();
        rawUri = request.uri();
        requestHeaders = request.requestHeaders().copy();
        upstreamAddress = origin;
    }
}
