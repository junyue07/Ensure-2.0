package com.ensure.contracts;

import java.util.Objects;

public record FieldProcessingResult(String itemId, ProcessingStatus processingStatus, String processedText) {
    public FieldProcessingResult {
        Objects.requireNonNull(itemId);
        Objects.requireNonNull(processingStatus);
        if (processingStatus == ProcessingStatus.REPLACE) Objects.requireNonNull(processedText);
    }

    @Override public String toString() {
        return "FieldProcessingResult[itemId=" + itemId + ", status=" + processingStatus + "]";
    }
}
