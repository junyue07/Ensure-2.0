package com.ensure.contracts;

import java.util.Objects;

public record TextCandidate(String itemId, String fieldPath, String fieldName, String originalText,
                            String configuredPath) {
    public TextCandidate(String itemId, String fieldPath, String fieldName, String originalText) {
        this(itemId, fieldPath, fieldName, originalText, fieldPath);
    }

    public TextCandidate {
        Objects.requireNonNull(configuredPath);
        Objects.requireNonNull(itemId);
        Objects.requireNonNull(fieldPath);
        Objects.requireNonNull(fieldName);
        Objects.requireNonNull(originalText);
    }

    @Override public String toString() { return "TextCandidate[itemId=" + itemId + "]"; }
}
