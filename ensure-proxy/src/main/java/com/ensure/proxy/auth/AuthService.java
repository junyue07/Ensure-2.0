package com.ensure.proxy.auth;

import com.ensure.contracts.RequestIdentity;
import com.ensure.engine.ratelimit.*;
import com.ensure.proxy.config.AuthConfig;
import com.ensure.proxy.config.AuthConfig.Account;

import java.io.IOException;
import java.security.*;
import java.util.*;
import java.util.function.LongSupplier;
import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.util.concurrent.TimeUnit.SECONDS;

/** 仅限单进程。会话只保存摘要、账户引用和签发时间，权限从当前账户解析。 */
public final class AuthService implements AutoCloseable {
    public record Login(String accessToken, String tokenType, int expiresIn) {
        @Override public String toString() { return "Login[redacted]"; }
    }
    private record Session(String username, long start) {}
    public static final class Capacity extends RuntimeException {}

    private final AuthConfig config;
    private final LongSupplier nanos;
    private final SecureRandom random = new SecureRandom();
    private final TrafficControl attempts;
    private final Map<String, Session> sessions = new HashMap<>();
    private volatile Map<String, Account> accounts;
    private boolean closed;

    public AuthService(AuthConfig config, LongSupplier nanos) throws IOException {
        this.config = config;
        this.nanos = nanos;
        accounts = config.accounts();
        attempts = new TrafficControl(new RateLimitPolicy(true, 60, config.loginsPerMinute(),
                RateLimitPolicy.Scope.IP, 1024, Map.of()), BanPolicy.OFF, nanos);
    }

    public boolean accept(String ip) {
        return attempts.check(ip, "/auth/login").rate().outcome() == RateLimitResult.Outcome.ALLOWED;
    }

    /** 密码计算在锁外的专用工作线程执行。签发前排除账户重载竞争。 */
    public Login login(String username, char[] password) {
        var snapshot = accounts;
        var user = snapshot.get(username);
        var hash = (user == null ? snapshot.values().iterator().next() : user).passwordHash();
        boolean matches;
        try {
            matches = hash.matches(password);
        } finally {
            Arrays.fill(password, '\0');
        }
        if (!matches || user == null || !user.enabled()) return null;
        byte[] entropy = new byte[32];
        random.nextBytes(entropy);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(entropy);
        synchronized (this) {
            if (closed || accounts != snapshot) return null;
            if (sessions.size() >= config.maxSessions()) expire();
            if (sessions.size() >= config.maxSessions()) throw new Capacity();
            sessions.put(digest(token), new Session(username, nanos.getAsLong()));
            return new Login(token, "Bearer", config.sessionSeconds());
        }
    }

    public synchronized RequestIdentity authenticate(String token, boolean logout) {
        String key = digest(token);
        var session = sessions.get(key);
        if (session == null) return null;
        var account = accounts.get(session.username());
        if (account == null || !account.enabled() || expired(session, nanos.getAsLong())) {
            sessions.remove(key);
            return null;
        }
        if (logout) sessions.remove(key);
        var permissions = new HashSet<String>();
        for (var role : account.roles()) permissions.addAll(config.permissions().get(role));
        return new RequestIdentity(account.userId(), account.username(), account.roles(), permissions);
    }

    /** 先完整验证文件，再一次替换。禁用、改密、删除或同名换人时销毁旧会话。 */
    public void reload() throws IOException {
        var next = config.accounts();
        synchronized (this) {
            if (closed) throw new IllegalStateException("认证服务已关闭");
            sessions.values().removeIf(s -> {
                var old = accounts.get(s.username());
                var user = next.get(s.username());
                return user == null || !user.enabled() || !user.userId().equals(old.userId())
                        || !user.passwordHash().equals(old.passwordHash());
            });
            accounts = next;
        }
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(US_ASCII)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("会话摘要不可用");
        }
    }

    private boolean expired(Session session, long now) {
        return now - session.start() >= SECONDS.toNanos(config.sessionSeconds());
    }

    private synchronized void expire() {
        long now = nanos.getAsLong();
        sessions.values().removeIf(s -> expired(s, now));
    }

    public void cleanup() {
        attempts.cleanup(() -> {});
        expire();
    }

    @Override public synchronized void close() {
        closed = true;
        sessions.clear();
    }
}
