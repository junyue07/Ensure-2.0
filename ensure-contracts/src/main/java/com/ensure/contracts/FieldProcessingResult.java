package com.ensure.contracts;

import java.util.Objects;

public record FieldProcessingResult(String itemId, ProcessingStatus processingStatus, String processedText,
                                    MaskAction action, boolean fallback) {
    public FieldProcessingResult(String id, ProcessingStatus status, String text) {
        this(id,status,text,switch(status) {
            case HIDE, FAILED -> MaskAction.HIDE;
            case KEEP -> MaskAction.KEEP;
            case REPLACE -> MaskAction.REPLACE;
        }, status==ProcessingStatus.FAILED);
    }
    public FieldProcessingResult {
        Objects.requireNonNull(itemId);
        Objects.requireNonNull(processingStatus);
        if (processingStatus == ProcessingStatus.REPLACE) Objects.requireNonNull(processedText);
    }

    @Override public String toString() {
        return "FieldProcessingResult[itemId=" + itemId + ", status=" + processingStatus + "]";
    }
}
