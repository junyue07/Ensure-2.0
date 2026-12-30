package com.ensure.proxy.config;

import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import static org.junit.jupiter.api.Assertions.*;

class AiConfigTest {
    @TempDir Path dir;
    private static final Path EXAMPLE = Path.of("../config/ai.example.json");
    private final JsonMapper json = new JsonMapper();

    @Test void explicitDefaultsAndOptIn() throws Exception {
        assertEquals(AiConfig.OFF, JsonRuleLoader.ai(Path.of("../config/ai.json")));
        assertTrue(JsonRuleLoader.ai(EXAMPLE).enabled());
        assertEquals(AiConfig.OFF, ProxyConfig.load("../config/proxy-masking.example.properties").ai());
    }

    @ParameterizedTest
    @ValueSource(strings={"workerThreads","queueCapacity","maxBatchSize","timeoutMs","intraOpThreads",
            "interOpThreads","maxProjects","maxTokens"})
    void capacitiesCannotBeMissingNegativeZeroOrUnbounded(String key) throws Exception {
        var doc = (ObjectNode) json.readTree(EXAMPLE.toFile());
        var file = dir.resolve("invalid.json");
        doc.remove(key);
        assertThrows(IOException.class, () -> JsonRuleLoader.ai(Files.writeString(file,doc.toString())));
        for (int n : new int[]{-1,0,Integer.MAX_VALUE}) {
            doc.put(key,n);
            assertThrows(IOException.class, () -> JsonRuleLoader.ai(Files.writeString(file,doc.toString())));
        }
    }

    @Test void strictFieldsAndPaths() throws Exception {
        var doc = Files.readString(EXAMPLE);
        for (var invalid : new String[]{doc.replace("./models"," "),doc.replace("true","1"),
                doc.replace("true","true, \"enabled\":false"),doc.replace("true","true,\"extra\":1"),doc+"{}"}) {
            assertThrows(IOException.class, () -> JsonRuleLoader.ai(Files.writeString(dir.resolve("bad"),invalid)));
        }
        var policy = Files.readString(Path.of("../config/masking-ai.example.json"));
        var response = TestConfigFiles.demoResponse();
        for (String invalid : new String[]{policy.replace("HYBRID","UNKNOWN"),
                policy.replace("\"sources\": {","\"sources\": {\"/demo/student\":{\"/data/email\":\"MODEL_ONLY\"},")}) {
            assertThrows(IOException.class, () -> JsonRuleLoader.parseMasking(
                    invalid.getBytes(java.nio.charset.StandardCharsets.UTF_8),response));
        }
    }
}
