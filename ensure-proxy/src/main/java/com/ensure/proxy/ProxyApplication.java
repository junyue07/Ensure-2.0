package com.ensure.proxy;

import com.ensure.engine.FieldProcessor;
import com.ensure.engine.masking.AuthorizationContextProvider;
import com.ensure.engine.masking.PolicyBasedFieldProcessor;
import com.ensure.engine.masking.RuleSensitiveDetector;
import com.ensure.proxy.audit.AsyncAuditPublisher;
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
        rules = new RuleReloadService(config.rules(), config.maskingPath(), config.responsePolicy());
        audit = new AsyncAuditPublisher(config.auditQueueCapacity(), event -> LOG.info("securityEvent={}", event));
        workers = Schedulers.newBoundedElastic(4, 32, "waf");
        try {
            adapter = new WafRequestFilterAdapter(rules.chain(), audit, workers);
            workers.schedulePeriodically(adapter::cleanup, 1, 1, TimeUnit.SECONDS);
            if (config.maskingPath() != null) {
                processor = new PolicyBasedFieldProcessor(rules::maskingSnapshot, provider, new RuleSensitiveDetector(), audit);
            }
            List<ResponseFilter> responses = config.responsePolicy().enabled()
                    ? List.of(new JsonResponseFilter(config, processor, workers)) : List.of();
            server = new ReverseProxyServer(config, List.of(adapter), responses);
        } catch (RuntimeException failure) {
            closeServices();
            throw failure;
        }
    }

    public static void main(String[] args) {
        try {
            var config = ProxyConfig.load(args);
            try (var app = new ProxyApplication(config)) {
                Runtime.getRuntime().addShutdownHook(new Thread(app::close, "proxy-shutdown"));
                LOG.info("HTTP 代理已启动 {}:{}", config.host(), app.port());
                app.server.awaitClose();
            }
        } catch (IOException | RuntimeException failure) {
            LOG.error("代理启动失败：{}", failure.getMessage());
            System.exit(1);
        }
    }

    public int port() { return server.port(); }
    public WafRequestFilterAdapter.Stats stats() { return adapter.stats(); }
    public AsyncAuditPublisher.Stats auditStats() { return audit.stats(); }
    public RuleReloadService.Status maskingStatus() { return rules.maskingStatus(); }
    public boolean unban(String clientIp) { return adapter.unban(clientIp); }

    /** 先排空在途请求，再关闭检测和审计，避免丢失最后一批事件。 */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            server.close();
        } finally {
            closeServices();
        }
        LOG.info("代理已关闭");
    }

    private void closeServices() {
        rules.close();
        workers.dispose();
        audit.close();
    }
}
