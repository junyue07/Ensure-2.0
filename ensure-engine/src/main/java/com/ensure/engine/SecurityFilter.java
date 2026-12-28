package com.ensure.engine;

/** 实现必须无请求级共享状态，供多个线程并发调用。 */
public interface SecurityFilter {
    String name();
    int order();
    DetectionResult detect(SecurityRequestContext context, RuleSnapshot snapshot);
}
