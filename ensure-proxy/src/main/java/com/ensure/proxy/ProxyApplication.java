package com.ensure.proxy;

import com.ensure.engine.FieldProcessor;
import com.ensure.engine.masking.AuthorizationContextProvider;
import com.ensure.engine.masking.PolicyBasedFieldProcessor;
import com.ensure.engine.masking.RuleSensitiveDetector;
import com.ensure.proxy.audit.AsyncAuditPublisher;
import com.ensure.proxy.auth.AuthFilter;
import com.ensure.proxy.auth.CustomerSessionFilter;
import com.ensure.proxy.client.RemoteAuthorizationClient;
import com.ensure.proxy.filter.RequestFilter;
import com.ensure.proxy.ai.AiDispatcher;
import com.ensure.proxy.ai.OnnxBackend;
import com.ensure.proxy.filter.JsonResponseFilter;
import com.ensure.proxy.filter.ResponseFilter;
import com.ensure.proxy.config.ProxyConfig;
import com.ensure.proxy.config.RuleReloadService;
import com.ensure.proxy.filter.WafRequestFilterAdapter;
import com.ensure.proxy.server.ReverseProxyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.TimeUnit;

public final class ProxyApplication implements AutoCloseable {
    private static final Logger LOG = LoggerFactory.getLogger(ProxyApplication.class);
    private final RuleReloadService rules;
    private final AsyncAuditPublisher audit;
    private final Scheduler workers;
    private final WafRequestFilterAdapter adapter;
    private final ReverseProxyServer server;
    private final AiDispatcher ai;
    private AuthFilter auth;
    private RemoteAuthorizationClient remote;
    private boolean closed;

    public ProxyApplication(ProxyConfig config) throws IOException {
        this(config, FieldProcessor.hideAll(), AuthorizationContextProvider.DENY);
    }

    public ProxyApplication(ProxyConfig config, FieldProcessor processor) throws IOException {
        this(config, processor, AuthorizationContextProvider.DENY);
    }

    /** 只接受服务端注入的授权方。正式入口不会从 HTTP 头构造业务身份。 */
    public static ProxyApplication withAuthorization(ProxyConfig config, AuthorizationContextProvider provider)
            throws IOException {
        if (config.maskingPath() == null) throw new IllegalArgumentException("必须配置 masking.path");
        return new ProxyApplication(config, FieldProcessor.hideAll(), provider);
    }

    private ProxyApplication(ProxyConfig config, FieldProcessor processor, AuthorizationContextProvider provider)
            throws IOException {
        this(config, processor, provider, null);
    }

    ProxyApplication(ProxyConfig config, FieldProcessor processor, AuthorizationContextProvider provider,
                     AiDispatcher.Backend testBackend) throws IOException {
        this(config,processor,provider,testBackend,null);
    }

    ProxyApplication(ProxyConfig config, com.ensure.proxy.ai.SharedModel model) throws IOException {
        this(config,FieldProcessor.hideAll(),AuthorizationContextProvider.DENY,null,model);
    }

    private ProxyApplication(ProxyConfig config, FieldProcessor processor, AuthorizationContextProvider provider,
                             AiDispatcher.Backend testBackend, com.ensure.proxy.ai.SharedModel shared) throws IOException {
        rules = new RuleReloadService(config.rules(), config.maskingPath(), config.responsePolicy(), config.ai().enabled(),config.siteId());
        try {
            long start = System.nanoTime();
            ai = config.ai().enabled() ? openAi(config, shared==null ? testBackend : shared.acquire()) : null;
            if (ai != null) LOG.info("AI initMs={}", (System.nanoTime() - start) / 1_000_000);
        } catch (IOException failure) {
            rules.close();
            throw failure;
        }
        audit = new AsyncAuditPublisher(config.auditQueueCapacity(), event -> LOG.info("siteId={} securityEvent={}", config.siteId(),event),rules.metrics.segments());
        rules.metrics.publisher=audit;
        workers = Schedulers.newBoundedElastic(4, 32, "waf");
        try {
            adapter = new WafRequestFilterAdapter(rules.chain(), audit, workers);
            workers.schedulePeriodically(adapter::cleanup, 1, 1, TimeUnit.SECONDS);
            if (config.auth() != null) {
                auth = new AuthFilter(config.auth(), workers, audit);
                workers.schedulePeriodically(auth::cleanup, 30, 30, TimeUnit.SECONDS);
            }
            if (config.maskingPath() != null) {
                processor = new PolicyBasedFieldProcessor(rules::maskingSnapshot, provider, new RuleSensitiveDetector(), audit, ai);
            }
            if (config.remote()!=null) remote=new RemoteAuthorizationClient(config,workers);
            List<ResponseFilter> responses = config.responsePolicy().enabled()
                    ? List.of(new JsonResponseFilter(config, processor, workers, remote)) : List.of();
            List<RequestFilter> requests = remote!=null ? List.of(new CustomerSessionFilter(config.remote()),adapter)
                    : auth == null ? List.of(adapter) : List.of(auth, adapter);
            server = new ReverseProxyServer(config, requests, responses,rules);
            if (config.transport()==null) rules.bound();
        } catch (IOException | RuntimeException | Error failure) {
            closeServices();
            throw failure;
        }
    }

    private static AiDispatcher openAi(ProxyConfig config, AiDispatcher.Backend supplied) throws IOException {
        if (Schedulers.isInNonBlockingThread()) throw new IOException("禁止在非阻塞线程加载模型");
        try {
            var backend = supplied == null ? new OnnxBackend(config.ai()) : supplied;
            try {
                return new AiDispatcher(config.ai(), backend,config.siteId());
            } catch (RuntimeException | Error failed) {
                try (backend) { throw failed; }
            }
        } catch (Exception | LinkageError failure) {
            throw new IOException("AI 初始化失败，请检查 -Pai 构建、模型目录、部署清单和原生依赖", failure);
        }
    }

    public static void main(String[] args) {
        try {
            if (args.length==2 && "--sites".equals(args[0])) {
                try (var sites=new MultiSiteServer(com.ensure.proxy.config.Sites.load(java.nio.file.Path.of(args[1])))) {
                    Runtime.getRuntime().addShutdownHook(new Thread(sites::close,"sites-shutdown"));
                    String stop=System.getProperty("proxy.stopFile");
                    if (stop==null) sites.awaitClose();
                    else while (!java.nio.file.Files.exists(java.nio.file.Path.of(stop))) TimeUnit.MILLISECONDS.sleep(200);
                }
                return;
            }
            var config = ProxyConfig.load(args);
            try (var app = new ProxyApplication(config)) {
                Runtime.getRuntime().addShutdownHook(new Thread(app::close, "proxy-shutdown"));
                LOG.info("HTTP 代理已启动 {}:{}", config.host(), app.port());
                String stop = System.getProperty("proxy.stopFile");
                if (stop == null) app.server.awaitClose();
                else {
                    // 可选本地生命周期信号，由主线程等待，退出时复用原有关闭流程。
                    var signal = java.nio.file.Path.of(stop);
                    while (!java.nio.file.Files.exists(signal)) java.util.concurrent.TimeUnit.MILLISECONDS.sleep(200);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException failure) {
            LOG.error("代理启动失败：{}", failure.getMessage());
            System.exit(1);
        }
    }

    void bound() { rules.bound(); }
    com.ensure.proxy.handler.ProxyHandler handler() { return server.handler(); }

    public int port() { return server.port(); }
    public void reloadAccounts() throws IOException {
        if (auth == null) throw new IllegalStateException("认证已关闭");
        auth.reload();
    }
    public WafRequestFilterAdapter.Stats stats() { return adapter.stats(); }
    public AsyncAuditPublisher.Stats auditStats() { return audit.stats(); }
    com.ensure.engine.masking.MaskingPolicySnapshot confirmedMask(long version, String digest) {
        return rules.confirmedMask(version, digest);
    }

    public AiDispatcher.Stats aiStats() { return ai == null ? null : ai.stats(); }
    public RemoteAuthorizationClient.Stats remoteStats() { return remote==null ? null : remote.stats(); }
    public RuleReloadService.Status maskingStatus() { return rules.maskingStatus(); }
    public boolean unban(String clientIp) { return adapter.unban(clientIp); }

    /** 先排空在途请求，再关闭检测和审计，避免丢失最后一批事件。 */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            if (ai != null) ai.stopAccepting();
            server.close();
        } finally {
            closeServices();
        }
        LOG.info("代理已关闭");
    }

    private void closeServices() {
        rules.close();
        if (auth != null) auth.close();
        if (remote != null) remote.close();
        if (ai != null) {
            ai.close();
            LOG.info("AI 统计 {}", ai.stats());
        }
        workers.dispose();
        audit.close();
    }
}
