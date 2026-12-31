package com.ensure.proxy.ai;

import com.ensure.contracts.TextCandidate;
import com.ensure.engine.masking.SensitiveDetector.Result;
import com.ensure.proxy.config.AiConfig;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** 每个调度器拥有一个租约。仅在所有站点线程真正退出后释放共享的原生模型。 */
public final class SharedModel implements AutoCloseable {
    private final AiDispatcher.Backend model;
    private int references=1;
    private boolean closed;

    public SharedModel(AiDispatcher.Backend model) { this.model=model; }

    public static boolean compatible(AiConfig a,AiConfig b) throws java.io.IOException {
        return Path.of(a.modelDirectory()).toRealPath().equals(Path.of(b.modelDirectory()).toRealPath())
                && a.intraOpThreads()==b.intraOpThreads() && a.interOpThreads()==b.interOpThreads()
                && a.maxBatchSize()==b.maxBatchSize() && a.maxProjects()==b.maxProjects() && a.maxTokens()==b.maxTokens();
    }

    public synchronized AiDispatcher.Backend acquire() {
        if (closed) throw new IllegalStateException();
        references++;
        return new AiDispatcher.Backend() {
            private final AtomicBoolean released=new AtomicBoolean();
            public List<Result> infer(List<TextCandidate> items) { return infer(items,()->false); }
            public List<Result> infer(List<TextCandidate> items,BooleanSupplier expired) {
                if (released.get()) throw new IllegalStateException();
                return model.infer(items,expired);
            }
            public void close() {
                if (released.compareAndSet(false,true)) release();
            }
        };
    }

    private synchronized void release() {
        if (--references==0) {
            try { model.close(); }
            catch (Exception failure) { throw new IllegalStateException("共享模型关闭失败"); }
        }
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed=true;
        release();
    }
}
