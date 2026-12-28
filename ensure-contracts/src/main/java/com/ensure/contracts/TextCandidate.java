package com.ensure.contracts;

import java.util.Objects;

public record TextCandidate(String itemId, String fieldPath, String fieldName, String originalText) {
    public TextCandidate {
        Objects.requireNonNull(itemId);
        Objects.requireNonNull(fieldPath);
        Objects.requireNonNull(fieldName);
        Objects.requireNonNull(originalText);
    }

    @Override public String toString() { return "TextCandidate[itemId=" + itemId + "]"; }
}
