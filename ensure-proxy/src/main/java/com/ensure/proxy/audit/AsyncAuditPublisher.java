package com.ensure.proxy.audit;

import com.ensure.contracts.SecurityEvent;
import com.ensure.contracts.SecurityEventPublisher;

import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/** 单消费者只处理安全事件元数据，不引用请求上下文。 */
public final class AsyncAuditPublisher implements SecurityEventPublisher, AutoCloseable {
    public record Stats(int queued, long succeeded, long failed, long dropped) {}

    private final ArrayBlockingQueue<Object> queue;
    private final TraceSegments segments;
    private final SecurityEventPublisher sink;
    private final Thread consumer;
    private final LongAdder succeeded = new LongAdder();
    private final LongAdder failed = new LongAdder();
    private final LongAdder dropped = new LongAdder();
    private volatile boolean closed;

    public AsyncAuditPublisher(int capacity, SecurityEventPublisher sink) {
        this(capacity,sink,null);
    }

    public AsyncAuditPublisher(int capacity,SecurityEventPublisher sink,TraceSegments segments) {
        this.segments=segments;
        if (capacity < 1 || capacity > 65536) throw new IllegalArgumentException("无效的审计队列容量");
        queue = new ArrayBlockingQueue<>(capacity);
        this.sink = Objects.requireNonNull(sink);
        consumer = Thread.ofPlatform().daemon(true).name("ensure-audit").start(this::consume);
    }

    /** 不等待空位，队满只丢弃新事件，禁止回退到请求线程做日志 I/O。 */
    @Override
    public void publish(SecurityEvent event) {
        if (closed || !queue.offer(event)) {
            dropped.increment();
        } else if (closed && queue.remove(event)) {
            // 与关闭交错的投递不能留在已经退出的消费者队列中。
            dropped.increment();
        }
    }

    public void missingTerminal() {
        if(segments!=null)segments.dropped.increment();
    }

    public void terminal(com.ensure.proxy.config.AuditRow row) {
        if (segments!=null && (closed || !queue.offer(row) || (closed && queue.remove(row))))
            segments.dropped.increment();
    }

    private void consume() {
        try {
            while (!closed || !queue.isEmpty()) {
                Object event = queue.poll(50, TimeUnit.MILLISECONDS);
                if(segments!=null) segments.flush(false);
                if(event instanceof com.ensure.proxy.config.AuditRow row) {
                    segments.append(row);
                    continue;
                }
                if (event == null) continue;
                try {
                    sink.publish((SecurityEvent)event);
                    succeeded.increment();
                } catch (RuntimeException failure) {
                    failed.increment();
                }
            }
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
        } finally {
            if(segments!=null) segments.flush(true);
        }
    }

    public Stats stats() {
        return new Stats(queue.size(), succeeded.sum(), failed.sum(), dropped.sum());
    }

    /** 先停止接收并限时排空；超时后丢弃仍在队列中的事件，向消费者发送中断。 */
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            consumer.join(2000);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (consumer.isAlive()) {
            Object left;
            while ((left=queue.poll()) != null) {
                if(left instanceof SecurityEvent) dropped.increment();
                else segments.dropped.increment();
            }
            consumer.interrupt();
            try {
                consumer.join(100);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
