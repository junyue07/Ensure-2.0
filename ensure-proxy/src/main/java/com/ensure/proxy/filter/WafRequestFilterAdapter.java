package com.ensure.proxy.filter;

import com.ensure.contracts.*;
import com.ensure.engine.SecurityFilterChain;
import com.ensure.engine.SecurityRequestContext;
import com.ensure.engine.ratelimit.RateLimitResult;
import com.ensure.engine.ratelimit.TrafficControl;
import com.ensure.proxy.context.ProxyExchange;
import com.ensure.proxy.context.ProxyResponse;
import com.ensure.proxy.exception.ProxyFailure;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Scheduler;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.TimeUnit;
import static com.ensure.contracts.SecurityEvent.Type.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 在有界工作线程解析和检测请求，审计输出由独立消费者负责。 */
public final class WafRequestFilterAdapter implements RequestFilter {
    private static final Logger LOG = LoggerFactory.getLogger(WafRequestFilterAdapter.class);
    private final LongAdder publicationFailures = new LongAdder();
    private final LongAdder total = new LongAdder();
    private final LongAdder forwarded = new LongAdder();
    private final LongAdder alerts = new LongAdder();
    private final LongAdder blocked = new LongAdder();
    private final LongAdder limited = new LongAdder();
    private final LongAdder bans = new LongAdder();
    private final LongAdder bannedRequests = new LongAdder();
    private final LongAdder banCapacityMisses = new LongAdder();
    private final SecurityFilterChain chain;
    private final SecurityEventPublisher publisher;
    private final Scheduler workers;

    public WafRequestFilterAdapter(SecurityFilterChain chain, SecurityEventPublisher publisher, Scheduler workers) {
        this.chain = Objects.requireNonNull(chain);
        this.publisher = Objects.requireNonNull(publisher);
        this.workers = Objects.requireNonNull(workers);
    }

    public long publicationFailures() {
        return publicationFailures.sum();
    }

    public record Stats(long total, long forwarded, long ruleAlerts, long ruleBlocks, long rateLimited,
                        long bannedRequests, long activeBans, long cumulativeBans, int windowKeys,
                        int historySize, long banCapacityMisses) {}

    public Stats stats() {
        var traffic = chain.active().traffic();
        return new Stats(total.sum(), forwarded.sum(), alerts.sum(), blocked.sum(), limited.sum(),
                bannedRequests.sum(), traffic.activeBans(), bans.sum(), traffic.windowKeys(),
                traffic.historySize(), banCapacityMisses.sum());
    }

    public boolean unban(String clientIp) {
        var active = chain.active();
        if (!active.traffic().unban(clientIp)) return false;
        unbanned(active.rules().version());
        return true;
    }

    public void cleanup() {
        var active = chain.active();
        active.traffic().cleanup(() -> unbanned(active.rules().version()));
    }

    private void unbanned(long version) {
        publish(new SecurityEvent(UUID.randomUUID(), null, null, null, RiskLevel.LOW, SecurityAction.PASS,
                Instant.now(), version, IP_UNBANNED, 0, 0, null));
    }

    @Override
    public Mono<ProxyResponse> filter(ProxyExchange exchange, byte[] body) {
        return Mono.fromCallable(() -> inspect(exchange, body)).subscribeOn(workers);
    }

    /** Mono.fromCallable 将 null 转为空结果，沿用代理的继续执行语义。 */
    private ProxyResponse inspect(ProxyExchange exchange, byte[] body) {
        exchange.trail.checked=true;
        total.increment();
        // 本次检测从封禁检查到最后一条规则始终持有同一个已发布版本。
        var active = exchange.snapshot==null ? chain.active() : exchange.snapshot.active();
        if (active.traffic().isBanned(exchange.clientIp)) return denied(exchange);
        if (body.length > SecurityRequestContext.MAX_BODY_BYTES) {
            throw new ProxyFailure(ProxyFailure.Error.REQUEST_SIZE);
        }
        var headers = new LinkedHashMap<String, List<String>>();
        exchange.requestHeaders.forEach(entry ->
                headers.computeIfAbsent(entry.getKey(), ignored -> new ArrayList<>()).add(entry.getValue()));
        SecurityRequestContext context;
        try {
            context = new SecurityRequestContext(exchange.requestId, exchange.clientIp, exchange.method,
                    exchange.rawUri, headers, body);
        } catch (IllegalArgumentException malformed) {
            throw new ProxyFailure(ProxyFailure.Error.INVALID_INPUT);
        }

        long version = active.rules().version();
        var access = active.traffic().check(context.clientIp(), context.path());
        String route = access.routeId();
        if (route != null) exchange.attributes.put("routeId", route);
        if (access.expired()) unbanned(version);
        if (access.ban().outcome() == TrafficControl.BanOutcome.ACTIVE) return denied(exchange);
        if (access.rate().outcome() != RateLimitResult.Outcome.ALLOWED) {
            exchange.outcome = ProxyExchange.Outcome.LIMITED;
            limited.increment();
            publish(new SecurityEvent(UUID.randomUUID(), exchange.requestId, null, null, RiskLevel.MEDIUM,
                    SecurityAction.BLOCK, Instant.now(), version, RATE_LIMITED, elapsed(exchange), 0, route));
            if (access.ban().outcome() == TrafficControl.BanOutcome.CREATED) {
                bans.increment();
                publish(new SecurityEvent(UUID.randomUUID(), exchange.requestId, null, null, RiskLevel.HIGH,
                        SecurityAction.BLOCK, Instant.now(), version, IP_BANNED, elapsed(exchange),
                        access.ban().durationSeconds(), route));
            } else if (access.ban().outcome() == TrafficControl.BanOutcome.CAPACITY) {
                banCapacityMisses.increment();
            }
            var response = ProxyFailure.response(new ProxyFailure(ProxyFailure.Error.RATE_LIMITED), exchange.requestId);
            response.headers().set("Retry-After", Long.toString(access.retryAfterSeconds()));
            return response;
        }

        var decision = chain.evaluate(context, active.rules());
        for (var hit : decision.hits()) {
            exchange.trail.hit(hit.ruleId(),hit.ruleType().name(),hit.action().name());
            boolean alert = hit.action() == SecurityAction.ALERT;
            if (alert) alerts.increment();
            publish(new SecurityEvent(UUID.randomUUID(), exchange.requestId, hit.ruleId(), hit.ruleType(),
                    hit.riskLevel(), hit.action(), Instant.now(), version, alert ? RULE_ALERT : RULE_BLOCK,
                    elapsed(exchange), 0, route));
        }
        if (decision.action() == SecurityAction.BLOCK) {
            exchange.outcome = ProxyExchange.Outcome.BLOCK;
            blocked.increment();
            return ProxyFailure.response(new ProxyFailure(ProxyFailure.Error.BLOCKED), exchange.requestId);
        }
        if (decision.action()==SecurityAction.ALERT) exchange.outcome = ProxyExchange.Outcome.ALERT;
        forwarded.increment();
        return null;
    }

    private ProxyResponse denied(ProxyExchange exchange) {
        exchange.outcome = ProxyExchange.Outcome.BANNED;
        bannedRequests.increment();
        return ProxyFailure.response(new ProxyFailure(ProxyFailure.Error.BANNED), exchange.requestId);
    }

    private static long elapsed(ProxyExchange exchange) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - exchange.startNanos);
    }

    private void publish(SecurityEvent event) {
        try {
            publisher.publish(event);
        } catch (RuntimeException failure) {
            publicationFailures.increment();
            LOG.error("安全事件发布失败 eventId={} requestId={}", event.eventId(), event.requestId());
        }
    }
}
