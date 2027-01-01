package com.ensure.proxy;

import com.ensure.proxy.ai.*;
import com.ensure.proxy.audit.AsyncAuditPublisher;
import com.ensure.proxy.client.RemoteAuthorizationClient;
import com.ensure.proxy.config.*;
import com.ensure.proxy.filter.WafRequestFilterAdapter;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.handler.ssl.*;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.*;
import reactor.netty.tcp.SslProvider;

import javax.net.ssl.*;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/** 监听器只负责解析站点。路由表完成构造后才绑定端口，请求持有同一套业务组件直到返回。 */
public final class MultiSiteServer implements AutoCloseable {
    private static final org.slf4j.Logger LOG=LoggerFactory.getLogger(MultiSiteServer.class);
    private final Sites config;
    record Entry(ProxyConfig config, ProxyApplication app) {}
    private final Map<String,Entry> byId=new LinkedHashMap<>();
    private final Map<String,Entry> routes=new HashMap<>();
    private final List<DisposableServer> listeners=new ArrayList<>();
    private final DefaultChannelGroup clients=new DefaultChannelGroup(GlobalEventExecutor.INSTANCE,true);
    private final Phaser active=new Phaser(1);
    private final LongAdder rejectedTls=new LongAdder();
    private SharedModel model;
    private LabServer lab;
    private volatile boolean closing;

    public MultiSiteServer(Sites config) throws IOException {
        this.config=config;
        try {
            var keys=new HashSet<String>();
            var files=new HashSet<java.nio.file.Path>();
            var providers=new HashMap<String,SslProvider>();
            SslContext bootstrap=null;
            AiConfig shared=null;
            int workers=0;
            for (var site:config.sites()) {
                if (!site.enabled()) continue;
                var proxy=ProxyConfig.loadSite(site,site.properties());
                // 防止两个独立运行时因配置路径指向同一文件而联动热更新。
                if (!files.add(proxy.rules().path().toRealPath())
                        || proxy.maskingPath()!=null && !files.add(proxy.maskingPath().toRealPath())
                        || proxy.auth()!=null && !files.add(java.nio.file.Path.of(proxy.auth().accountsPath()).toRealPath()))
                    throw new IOException("站点必须独立配置规则、脱敏和账户文件");
                if (proxy.serviceKey()!=null && !keys.add(proxy.serviceKey().value()))
                    throw new IOException("站点间禁止复用服务凭据");
                if (proxy.upstreamPort()==config.httpPort() || proxy.upstreamPort()==config.httpsPort()) {
                    if (Set.of("localhost","127.0.0.1","[::1]").contains(proxy.upstreamHost())
                            || config.bind().equals(proxy.upstreamHost())) throw new IOException("上游指向监听端口");
                }
                if (config.httpsPort()!=0) {
                    var context=SiteTls.server(site);
                    if (bootstrap==null) bootstrap=context;
                    var provider=SslProvider.builder().sslContext(context).handshakeTimeoutMillis(5000)
                            .handlerConfigurator(handler->handler.handshakeFuture().addListener(done->{
                                if (!done.isSuccess()) proxy.transport().tlsErrors.increment();
                            })).build();
                    site.domains().forEach(domain -> providers.put(domain,provider));
                }
                if (proxy.ai().enabled()) {
                    workers+=proxy.ai().workerThreads();
                    if (workers>8) throw new IOException("AI 工作线程合计超过 8");
                    if (shared==null) {
                        shared=proxy.ai();
                        try { model=new SharedModel(new OnnxBackend(shared)); }
                        catch (Exception | LinkageError failed) { throw new IOException("共享模型初始化失败"); }
                        LOG.info("sharedModelLoaded=1");
                    } else if (!SharedModel.compatible(shared,proxy.ai())) throw new IOException("AI 模型或运行参数不兼容");
                }
                var entry=new Entry(proxy,new ProxyApplication(proxy,model));
                byId.put(site.siteId(),entry);
                site.domains().forEach(domain -> routes.put(domain,entry));
            }
            var channel = LabChannel.configured();
            if (channel != null && model != null) {
                if (byId.values().stream().anyMatch(entry -> entry.config.upstreamPort() == LabChannel.PORT))
                    throw new IOException("实验端口与上游冲突");
                lab = new LabServer(channel, Map.copyOf(byId), shared, model);
            }
            if (bootstrap!=null) {
                // 映射失败直接结束握手，绝不以首站作为未知 SNI 的业务回退。
                var ssl=SslProvider.builder().sslContext(bootstrap).handshakeTimeoutMillis(5000)
                        .setSniAsyncMappings((name,promise)->{
                            try {
                                if (name!=null) {
                                    var provider=providers.get(Sites.domain(name));
                                    if (provider!=null) return promise.setSuccess(provider);
                                }
                            } catch (IllegalArgumentException ignored) { }
                            rejectedTls.increment();
                            return promise.setFailure(new SSLHandshakeException("unrecognized_name"));
                        }).build();
                listeners.add(listener(config.httpsPort(),true).secure(ssl).bindNow());
            }
            if (config.httpPort()!=0) listeners.add(listener(config.httpPort(),false).bindNow());
            byId.values().forEach(e->e.app.bound());
            LOG.info("sites={} version={} http={} https={}",byId.keySet(),config.version(),config.httpPort(),config.httpsPort());
        } catch (IOException | RuntimeException | Error failed) {
            close();
            throw failed;
        }
    }

    private HttpServer listener(int port,boolean tls) {
        return HttpServer.create().host(config.bind()).port(port).forwarded(false)
                .doOnChannelInit((observer,channel,remote)->clients.add(channel))
                .handle((req,res)->handle(req,res,tls));
    }

    private static String serverName(HttpServerRequest req) {
        var holder=new String[1];
        req.withConnection(connection->{
            var handler=connection.channel().pipeline().get(SslHandler.class);
            if (handler!=null && handler.engine().getSession() instanceof ExtendedSSLSession session) {
                var names=session.getRequestedServerNames();
                if (names.size()==1 && names.getFirst() instanceof SNIHostName host) holder[0]=host.getAsciiName();
            }
        });
        return holder[0];
    }

    private Mono<Void> handle(HttpServerRequest req,HttpServerResponse res,boolean tls) {
        String sni=tls ? serverName(req) : null;
        String name;
        try {
            name=Sites.resolve(req.requestHeaders().getAll("Host"),tls,sni);
        } catch (IllegalArgumentException invalid) {
            if (tls) {
                var entry=sni==null ? null : routes.get(sni.toLowerCase(Locale.ROOT));
                if (entry!=null) entry.config.transport().tlsErrors.increment();
                else rejectedTls.increment();
            }
            return res.status(400).keepAlive(false).send();
        }
        var entry=routes.get(name);
        if (entry==null) return res.status(421).keepAlive(false).send();
        if (!tls && config.redirect()) {
            if (!req.uri().startsWith("/") || req.uri().contains("#") || req.uri().contains("\\"))
                return res.status(400).keepAlive(false).send();
            String domain=entry.config.transport().site.domains().getFirst();
            return res.status(308).header("Location","https://"+domain+":"+config.httpsPort()+req.uri())
                    .keepAlive(false).send();
        }
        if (closing || active.register()<0) return res.status(503).keepAlive(false).send();
        return Mono.defer(()->entry.app.handler().handle(req,res)).doFinally(signal->active.arriveAndDeregister());
    }

    public record Stats(String siteId,long requests,long forwarded,long maskedFields,long upstreamErrors,
                        long tlsErrors,long responseFailures,WafRequestFilterAdapter.Stats waf,
                        RemoteAuthorizationClient.Stats grants,AiDispatcher.Stats ai,AsyncAuditPublisher.Stats audit) {}

    public Stats stats(String siteId) {
        var entry=Objects.requireNonNull(byId.get(siteId));
        var t=entry.config.transport();
        var app=entry.app;
        return new Stats(siteId,t.requests.sum(),t.forwarded.sum(),t.masked.sum(),t.upstreamErrors.sum(),
                t.tlsErrors.sum(),t.fallbacks.sum(),app.stats(),app.remoteStats(),app.aiStats(),app.auditStats());
    }

    public long unassignedTlsErrors() { return rejectedTls.sum(); }
    public void awaitClose() { listeners.getFirst().onDispose().toFuture().join(); }

    @Override public synchronized void close() {
        if (closing) return;
        closing=true;
        if (lab != null) lab.close();
        listeners.forEach(DisposableServer::disposeNow);
        try {
            active.awaitAdvanceInterruptibly(active.arriveAndDeregister(),10,TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (TimeoutException ignored) {
            LOG.warn("站点请求排空超时");
        } finally {
            clients.close().awaitUninterruptibly();
            byId.forEach((id,entry)->{
                entry.app.close();
                LOG.info("siteStats={}",stats(id));
            });
            if (model!=null) model.close();
        }
    }
}
