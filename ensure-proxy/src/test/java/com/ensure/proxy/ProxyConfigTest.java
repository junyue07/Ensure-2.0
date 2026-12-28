package com.ensure.proxy;

import com.ensure.proxy.config.ProxyConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ProxyConfigTest {
    @TempDir Path directory;

    private Path external(String key, String value) throws IOException {
        var properties = new Properties();
        try (var defaults = getClass().getResourceAsStream("/proxy.properties")) {
            properties.load(defaults);
        }
        properties.setProperty(key, value);
        Path file = directory.resolve("proxy.properties");
        try (var writer = Files.newBufferedWriter(file)) {
            properties.store(writer, null);
        }
        return file;
    }

    @Test void auditCapacityIsConfigurableAndBounded() throws Exception {
        assertEquals(8, ProxyConfig.load(external("audit.queue-capacity", "8").toString()).auditQueueCapacity());
        for (String value : new String[]{"0", "65537"}) {
            var file = external("audit.queue-capacity", value);
            assertThrows(IllegalArgumentException.class, () -> ProxyConfig.load(file.toString()));
        }
    }

    @Test
    void requestLimitMatchesEngineBoundary() throws IOException {
        int max = com.ensure.engine.SecurityRequestContext.MAX_BODY_BYTES;
        assertEquals(max, ProxyConfig.load(external("proxy.max-request-size", "" + max).toString()).maxRequestSize());
        Path file = external("proxy.max-request-size", "" + (max + 1));
        var failure = assertThrows(IllegalArgumentException.class, () -> ProxyConfig.load(file.toString()));
        assertTrue(failure.getMessage().contains("proxy.max-request-size"));
        assertTrue(failure.getMessage().contains(Integer.toString(max)));
    }

    @Test
    void bundledAndExternalConfig() throws IOException {
        assertEquals(new ProxyConfig("127.0.0.1", 18080, "127.0.0.1", 19090,
                3000, 5000, 1048576, 2097152), ProxyConfig.load());
        assertEquals("http://localhost:19090", ProxyConfig.load(external("upstream.host", "localhost").toString()).origin());
    }

    @ParameterizedTest
    @ValueSource(strings = {"rules.reload-enabled=maybe", "rules.reload-interval-ms=0", "rules.path="})
    void invalidReloadOptions(String entry) throws IOException {
        String[] pair = entry.split("=", 2);
        var file = external(pair[0], pair[1]);
        var failure = assertThrows(IllegalArgumentException.class, () -> ProxyConfig.load(file.toString()));
        assertTrue(failure.getMessage().contains(pair[0]));
    }

    @Test
    void pathsResolveFromWorkingDirectory() throws IOException {
        var config = ProxyConfig.load(external("rules.path", "config/sample.json").toString());
        assertEquals(Path.of("config/sample.json").toAbsolutePath(), config.rules().path());
        assertTrue(config.rules().reloadEnabled());
        assertEquals(3000, config.rules().reloadIntervalMs());
        var absolute = directory.resolve("sample.json");
        assertEquals(absolute, ProxyConfig.load(external("rules.path", absolute.toString()).toString()).rules().path());
        assertFalse(ProxyConfig.load(external("rules.reload-enabled", "false").toString()).rules().reloadEnabled());
    }

    @ParameterizedTest
    @ValueSource(strings = {"proxy.port=0", "upstream.port=65536", "proxy.host=", "upstream.host=localhost/path",
            "upstream.scheme=https", "proxy.connect-timeout-ms=-2", "proxy.response-timeout-ms=0",
            "proxy.max-request-size=0", "proxy.max-response-size=1MB"})
    void invalidSettingsNameTheKey(String entry) throws IOException {
        String[] pair = entry.split("=", 2);
        Path file = external(pair[0], pair[1]);
        var error = assertThrows(IllegalArgumentException.class, () -> ProxyConfig.load(file.toString()));
        assertTrue(error.getMessage().contains(pair[0]));
    }
}
