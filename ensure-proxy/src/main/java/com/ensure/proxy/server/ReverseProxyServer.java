package com.ensure.proxy.server;

import com.ensure.proxy.client.UpstreamClient;
import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.filter.RequestFilter;
import com.ensure.proxy.filter.ResponseFilter;
import com.ensure.proxy.handler.ProxyHandler;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.util.concurrent.GlobalEventExecutor;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.resources.ConnectionProvider;

import java.util.List;
import java.util.concurrent.Phaser;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ReverseProxyServer implements AutoCloseable {
    private final ConnectionProvider pool = ConnectionProvider.create("fixed-upstream");
    private final DefaultChannelGroup clients = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE, true);
    private final Phaser inFlight = new Phaser(1);
    private final ProxyHandler handler;
    private final DisposableServer server;
    private volatile boolean stopping;

    public ReverseProxyServer(ProxyConfig config, List<RequestFilter> requests, List<ResponseFilter> responses) {
        this(config,requests,responses,null);
    }

    public ReverseProxyServer(ProxyConfig config, List<RequestFilter> requests, List<ResponseFilter> responses,
                              com.ensure.proxy.config.RuleReloadService rules) {
        try {
            handler = new ProxyHandler(config, new UpstreamClient(config, pool), requests, responses,rules);
            if (config.transport()!=null) {
                server=null;
                return;
            }
            server = HttpServer.create().host(config.host()).port(config.port()).forwarded(false)
                    .doOnConnection(connection -> clients.add(connection.channel()))
                    .handle((request, response) -> {
                        if (stopping || inFlight.register() < 0) return response.status(503).keepAlive(false).send();
                        return handler.handle(request, response).doFinally(signal -> inFlight.arriveAndDeregister());
                    }).bindNow();
        } catch (RuntimeException failure) {
            pool.dispose();
            throw failure;
        }
    }

    public ProxyHandler handler() { return handler; }

    public int port() {
        return server.port();
    }

    public void awaitClose() {
        server.onDispose().toFuture().join();
    }

    /** 在生命周期线程停止监听，给在途请求留出有限时间，最后关闭长连接与上游池。 */
    @Override
    public synchronized void close() {
        if (stopping) return;
        stopping = true;
        if (server!=null) server.disposeNow();
        try {
            inFlight.awaitAdvanceInterruptibly(inFlight.arriveAndDeregister(), 10, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException ignored) {
            // 超出宽限期的请求随客户端连接一起取消。
        } finally {
            clients.close().awaitUninterruptibly();
            pool.disposeLater().toFuture().join();
        }
    }
}
