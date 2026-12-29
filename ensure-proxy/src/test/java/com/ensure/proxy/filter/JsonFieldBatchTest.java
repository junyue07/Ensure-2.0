package com.ensure.proxy.filter;

import com.ensure.contracts.FieldProcessingResult;
import com.ensure.contracts.TextCandidate;
import com.ensure.engine.FieldResults;
import com.ensure.proxy.config.ResponsePolicy;
import com.ensure.proxy.config.ProtectionPath;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static com.ensure.contracts.ProcessingStatus.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class JsonFieldBatchTest {
    private final ResponsePolicy policy = new ResponsePolicy(true, Map.of("/test", List.of("/x")),
            5, 12, 4, 5, 7, 1000, FieldResults.FailureMode.ERROR);
    private final JsonMapper mapper = JsonFieldBatch.mapper(policy);

    private JsonFieldBatch parse(String body, String... paths) throws IOException {
        return JsonFieldBatch.parse(mapper, policy, "r", java.util.Arrays.stream(paths)
                .map(ProtectionPath::compile).toList(), body.getBytes(UTF_8));
    }

    @Test void escapedNamesEmptyKeyAndNestedArrays() throws Exception {
        var batch = parse("[[{\"a/b~c\":\"中文🙂\",\"\":\"\"},[\"中文🙂\"]]]",
                "/0/0/a~1b~0c", "/0/0/", "/0/1/0");
        assertEquals(List.of("a/b~c", "", "0"), batch.items().stream().map(TextCandidate::fieldName).toList());
        assertEquals(List.of("中文🙂", "", "中文🙂"), batch.items().stream().map(TextCandidate::originalText).toList());
        assertEquals("/0/0/a~1b~0c", batch.items().getFirst().fieldPath());
        assertEquals(3, batch.items().stream().map(TextCandidate::itemId).distinct().count());
        assertThrows(UnsupportedOperationException.class, () -> batch.items().clear());
        var results = List.of(new FieldProcessingResult("r:2", HIDE, null),
                new FieldProcessingResult("r:1", KEEP, null), new FieldProcessingResult("r:0", REPLACE, "已处理🚀"));
        var tree = mapper.readTree(batch.rebuild(mapper, policy, results, 1024));
        assertEquals("已处理🚀", tree.at("/0/0/a~1b~0c").textValue());
        assertEquals("", tree.at("/0/0/").textValue());
        assertEquals(FieldResults.HIDDEN, tree.at("/0/1/0").textValue());
    }

    @Test void exactNumbersBooleansAndNullSurviveRebuild() throws Exception {
        var batch = parse("""
                {"x":"abc","n":1234567890123456789012345,"p":0.123456789012345678900,"a":true,"b":false,"c":null}
                """, "/x");
        var result = batch.rebuild(mapper, policy, List.of(new FieldProcessingResult("r:0", HIDE, null)), 1024);
        var tree = mapper.readTree(result);
        assertTrue(tree.get("n").isIntegralNumber());
        assertEquals("1234567890123456789012345", tree.get("n").bigIntegerValue().toString());
        assertEquals("0.123456789012345678900", tree.get("p").decimalValue().toPlainString());
        assertTrue(tree.get("a").isBoolean() && tree.get("a").booleanValue());
        assertTrue(tree.get("b").isBoolean() && !tree.get("b").booleanValue());
        assertTrue(tree.get("c").isNull());
    }

    @Test void countsUnicodeCodePointsAtBothLimits() throws Exception {
        assertEquals(2, parse("[\"😀😀😀😀😀\",\"你好\"]", "/0", "/1").items().size());
    }

    @Test void rejectsExcessTotal() {
        assertThrows(IOException.class, () -> parse("[\"1234\",\"5678\"]", "/0", "/1"));
    }

    @Test void rejectsLongSingleField() {
        assertThrows(IOException.class, () -> parse("{\"x\":\"123456\"}", "/x"));
    }

    @Test void rejectsExcessNodesEvenOutsideSelectedPaths() {
        assertThrows(IOException.class, () -> parse("[\"x\",1,2,3,4,5,6,7,8,9,10,11]", "/0"));
    }

    @Test void enforcesDepthOutsideSelectedPaths() throws Exception {
        assertEquals(1, parse("[\"x\",[[[[]]]]]", "/0").items().size());
        assertThrows(IOException.class, () -> parse("[\"x\",[[[[[]]]]]]", "/0"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[]", "null", "0", "{}", "{\"x\":null}", "{\"x\":42}", "{\"x\":false}",
            "{\"x\":{}}", "{\"x\":\"ok\"} {}", "{\"x\":\"ok\",\"other\":{\"y\":1,\"y\":2}}", "{\"x\":", ""})
    void rejectsInvalidOrMissingRequiredField(String body) {
        assertThrows(IOException.class, () -> parse(body, "/x"));
    }

    @Test void rejectsMalformedUtf8() {
        assertThrows(IOException.class, () -> JsonFieldBatch.parse(mapper, policy, "r", List.of(ProtectionPath.compile("/x")),
                new byte[]{'{','"','x','"',':','"',(byte) 0xff,'"','}'}));
    }

    @Test void wildcardExpandsIntoEscapedStandardPointersAndLiteralStar() throws Exception {
        var batch = parse("{\"a/b~\":[{\"*\":\"林\"},{\"*\":\"禾\"}],\"~2\":\"甲\"}",
                "/a~1b~0/*/~2", "/~02");
        assertEquals(List.of("/a~1b~0/0/*", "/a~1b~0/1/*", "/~02"),
                batch.items().stream().map(TextCandidate::fieldPath).toList());
        assertEquals("*", batch.items().getFirst().fieldName());
        assertEquals("/a~1b~0/*/~2", batch.items().getFirst().configuredPath());
        var results = batch.items().stream().map(item -> new FieldProcessingResult(item.itemId(), HIDE, null)).toList();
        var root = mapper.readTree(batch.rebuild(mapper, policy, results, 1024));
        for (var item : batch.items()) assertEquals(FieldResults.HIDDEN, root.at(item.fieldPath()).asText());
    }

    @Test void wildcardNeverMatchesAnObjectEvenIfKeyIsStar() {
        assertThrows(IOException.class, () -> parse("{\"a\":{\"*\":{\"x\":\"x\"}}}", "/a/*/x"));
    }

    @Test void directArrayOfStringsHasIndividualTargets() throws Exception {
        var batch = parse("[\"甲\",\"乙\",\"丙\",\"丁\"]", "/*");
        assertEquals(List.of("/0", "/1", "/2", "/3"), batch.items().stream().map(TextCandidate::fieldPath).toList());
        var results = batch.items().stream().map(item -> new FieldProcessingResult(item.itemId(), REPLACE,
                item.fieldName())).toList();
        assertEquals("[\"0\",\"1\",\"2\",\"3\"]", new String(batch.rebuild(mapper, policy, results, 1024), UTF_8));
    }

    @Test void expandedPathsShareFieldAndTextBudgets() {
        assertThrows(IOException.class, () -> parse("[\"a\",\"b\",\"c\",\"d\",\"e\"]", "/*"));
        assertThrows(IOException.class, () -> parse("[\"1234\",\"5678\"]", "/*"));
        assertThrows(IOException.class, () -> parse("[\"a\",\"123456\"]", "/*"));
    }
}
