package com.ensure.engine;

import com.ensure.contracts.FieldProcessingResult;
import com.ensure.contracts.TextCandidate;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.ensure.contracts.ProcessingStatus.*;
import static com.ensure.engine.FieldResults.FailureMode;
import static org.junit.jupiter.api.Assertions.*;

class FieldResultsTest {
    private final List<TextCandidate> items = List.of(new TextCandidate("a", "/a", "a", "相同"),
            new TextCandidate("b", "/b", "b", "相同"));
    private final FieldProcessingResult keep = new FieldProcessingResult("a", KEEP, null);

    @Test void followsIdsNotOrderOrText() {
        var replacement = new FieldProcessingResult("b", REPLACE, "新文本");
        assertEquals(List.of("相同", "新文本"), FieldResults.resolve(items, List.of(replacement, keep), FailureMode.ERROR));
        assertFalse(items.toString().contains("相同"));
        assertFalse(replacement.toString().contains("新文本"));
    }

    @Test void rejectsMissing() {
        assertThrows(IllegalArgumentException.class, () -> FieldResults.resolve(items, List.of(keep), FailureMode.HIDE));
    }

    @Test void rejectsDuplicate() {
        assertThrows(IllegalArgumentException.class, () -> FieldResults.resolve(items, List.of(keep, keep), FailureMode.HIDE));
    }

    @Test void rejectsUnknown() {
        var unknown = new FieldProcessingResult("other", HIDE, null);
        assertThrows(IllegalArgumentException.class, () -> FieldResults.resolve(items, List.of(keep, unknown), FailureMode.HIDE));
    }

    @Test void failedFieldNeverFallsBackToOriginal() {
        var results = List.of(keep, new FieldProcessingResult("b", FAILED, "相同"));
        assertThrows(IllegalStateException.class, () -> FieldResults.resolve(items, results, FailureMode.ERROR));
        assertEquals(List.of("相同", FieldResults.HIDDEN), FieldResults.resolve(items, results, FailureMode.HIDE));
    }
}
