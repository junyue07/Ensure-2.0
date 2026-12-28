package com.ensure.engine.masking;

@FunctionalInterface
public interface MaskingStrategy {
    String mask(String original);
}
