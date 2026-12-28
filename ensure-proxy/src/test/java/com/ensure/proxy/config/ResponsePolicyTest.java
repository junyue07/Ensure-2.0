package com.ensure.proxy.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class ResponsePolicyTest {
    @Test void enabledExampleAndDisabledDefault() throws Exception {
        assertFalse(ProxyConfig.load().responsePolicy().enabled());
        var policy = ProxyConfig.load("../config/proxy-json.example.properties").responsePolicy();
        assertTrue(policy.enabled());
        assertEquals(5, policy.routes().get("/education").size());
        assertThrows(UnsupportedOperationException.class, () -> policy.routes().get("/education").clear());
        assertThrows(UnsupportedOperationException.class, () -> policy.routes().put("/a", List.of("/x")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"/p\":[]}", "{\"/p\":[1]}", "{\"/p\":[\"bad\"]}", "{\"/p\":[\"/x~2\"]}",
            "{\"/p\":[\"/x~\"]}", "{\"/p\":[\"/x\",\"/x\"]}", "{\"/p\":[\"/x\"],\"/p\":[\"/y\"]}"})
    void rejectsInvalidRouteDefinitions(String json) {
        var config = new Properties();
        config.setProperty("response.enabled", "true");
        config.setProperty("response.routes", json);
        assertThrows(IllegalArgumentException.class, () -> ResponsePolicy.load(config));
    }

    @ParameterizedTest
    @ValueSource(strings = {"max-fields=1", "max-depth=129", "max-nodes=0", "max-text-length=0",
            "max-total-length=0", "timeout-ms=0", "enabled=maybe", "failure-mode=PASS", "enabld=true"})
    void rejectsFieldCountOrInvalidLimitsBeforeStartup(String setting) {
        var config = new Properties();
        config.setProperty("response.enabled", "true");
        config.setProperty("response.routes", "{\"/p\":[\"/x\",\"/y\"]}");
        var pair = setting.split("=");
        config.setProperty("response." + pair[0], pair[1]);
        assertThrows(IllegalArgumentException.class, () -> ResponsePolicy.load(config));
    }
}
