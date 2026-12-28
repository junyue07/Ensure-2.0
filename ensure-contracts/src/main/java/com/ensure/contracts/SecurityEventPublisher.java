package com.ensure.contracts;

@FunctionalInterface
public interface SecurityEventPublisher {
    void publish(SecurityEvent event);
}
