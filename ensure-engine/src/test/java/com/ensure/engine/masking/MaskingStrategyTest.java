package com.ensure.engine.masking;

import com.ensure.contracts.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static com.ensure.contracts.MaskAction.*;
import static com.ensure.contracts.SensitiveType.*;
import static com.ensure.engine.FieldResults.HIDDEN;
import static com.ensure.engine.masking.MaskingStrategyRegistry.apply;
import static org.junit.jupiter.api.Assertions.*;

class MaskingStrategyTest {
    private final RuleSensitiveDetector detector = new RuleSensitiveDetector();

    @ParameterizedTest
    @CsvSource({
            "student,STUDENT_ID,0012345678,00******78",
            "student,STUDENT_ID,202300123456,20********56",
            "phone,PHONE,13800000000,138****0000",
            "email,EMAIL,student@example.com,s***@example.com",
            "email,EMAIL,a@example.org,***@example.org",
            "person,PERSON,林禾,林*",
            "person,PERSON,𠮷林禾,𠮷**"
    })
    void partial(String id, SensitiveType type, String value, String expected) {
        assertEquals(expected, apply(id, type, PARTIAL, value));
    }

    // 使用虚构的地区码和顺序码，不使用真实身份证样本。
    private String syntheticCard(String date) {
        String prefix = "990000" + date + "001";
        int sum = 0;
        for (int i = 0; i < prefix.length(); i++) sum += (prefix.charAt(i) - '0') * (1 << (17 - i));
        return prefix + "10X98765432".charAt(sum % 11);
    }

    @Test void dateAndChecksumAndConfigurableExposure() {
        String id = syntheticCard("20000229");
        assertEquals("*".repeat(16) + id.substring(16), apply("card", ID_CARD, PARTIAL, id));
        assertEquals("*".repeat(14) + id.substring(14), apply("card-last4", ID_CARD, PARTIAL, id));
        assertEquals(HIDDEN, apply("card", ID_CARD, PARTIAL, syntheticCard("20010229")));
        String invalid = id.substring(0, 17) + (id.endsWith("9") ? "0" : "9");
        assertEquals(HIDDEN, apply("card", ID_CARD, PARTIAL, invalid));
        assertFalse(detector.detect(item("id", invalid), ID_CARD).complete());
        assertEquals(ID_CARD, detector.detect(item("id", "证件" + id), null).entities().getFirst().type());
    }

    @Test void placeholdersAndStrictFallback() {
        assertEquals("[科研项目]", apply("project", PROJECT, REPLACE, "星河计划"));
        assertEquals("[科研机构]", apply("organization", ORGANIZATION, REPLACE, "星河实验室"));
        assertEquals(HIDDEN, apply("hide", PERSON, HIDE, "林禾"));
        assertEquals(HIDDEN, apply("keep", UNKNOWN, KEEP, "星河"));
        assertEquals(HIDDEN, apply("bad", PERSON, PARTIAL, "林禾"));
        assertEquals(HIDDEN, apply("email", EMAIL, PARTIAL, "a..b@example.com"));
        assertEquals(HIDDEN, apply("student", STUDENT_ID, PARTIAL, "12345678901"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"student", "phone", "email", "person", "card", "organization", "project", "hide"})
    void nullEmptyAndShortNeverEcho(String id) {
        for (var type : SensitiveType.values()) for (var action : MaskAction.values()) {
            if (!MaskingStrategyRegistry.supports(id, type, action)) continue;
            assertEquals(HIDDEN, apply(id, type, action, null));
            assertEquals(HIDDEN, apply(id, type, action, ""));
            assertNotEquals("林", apply(id, type, action, "林"));
        }
    }

    private TextCandidate item(String name, String text) {
        return new TextCandidate("a", "/" + name, name, text);
    }

    @Test void declaredPathIsNotNer() {
        var result = detector.detect(item("name", "林禾"), PERSON);
        assertEquals(DetectionSource.FIELD_RULE, result.entities().getFirst().detectionSource());
        assertTrue(detector.detect(item("notes", "林禾参与星河计划"), null).entities().isEmpty());
    }

    @Test void studentNumbersNeedFieldSemantics() {
        String text = "编号0012345678，202300123456";
        assertTrue(detector.detect(item("order", text), null).entities().isEmpty());
        var found = detector.detect(item("studentId", text), null).entities();
        assertEquals(List.of(STUDENT_ID, STUDENT_ID), found.stream().map(SensitiveEntity::type).toList());
    }

    @Test void unicodeOffsetsAndRepeatedMatches() {
        var result = detector.detect(item("notes", "🙂中文13800000000，a@example.com，13800000000"), null);
        var spans = EntityRanges.resolve(item("notes", "🙂中文13800000000，a@example.com，13800000000"),
                result.entities(), null);
        assertEquals(List.of(PHONE, EMAIL, PHONE), spans.stream().map(s -> s.entity().type()).toList());
        assertEquals(3, spans.getFirst().entity().start());
        assertEquals(14, spans.getFirst().entity().end());
        assertEquals(4, spans.getFirst().from());
        assertTrue(result.entities().stream().allMatch(e -> e.detectionSource() == DetectionSource.REGEX));
    }

    @Test void excessWorkIsIncompleteNotEmptySuccess() {
        assertFalse(detector.detect(item("notes", "a".repeat(16385)), null).complete());
        assertFalse(detector.detect(item("notes", "13800000000 ".repeat(129)), null).complete());
    }
}
