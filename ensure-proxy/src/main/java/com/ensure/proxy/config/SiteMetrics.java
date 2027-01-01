package com.ensure.proxy.config;

import com.ensure.proxy.context.ProxyExchange;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.*;
import java.util.*;

/** 业务线程仅更新内存，轮询线程复制后在锁外写文件。 */
public final class SiteMetrics {
    private final Path dir;
    private final String site;
    private final UUID instance;
    private final ObjectMapper json = new ObjectMapper();
    private final TreeMap<Long,Bucket> buckets=new TreeMap<>();
    public com.ensure.proxy.audit.TraceSegments segments() {
        return dir==null?null:new com.ensure.proxy.audit.TraceSegments(dir.resolveSibling("audit"),instance);
    }
    public com.ensure.proxy.audit.AsyncAuditPublisher publisher;
    private long cleanup;
    private long seq;

    SiteMetrics(String root,String site,String id) {
        this.site=site;
        instance=UUID.fromString(id);
        dir=root.isBlank()?null:Path.of(root,site,"minutes");
    }

    private static final class Bucket {
        long first, last, requests,blocked,alerts,limited,banned,masked,partial,replaced,hidden,fallback;
        Bucket(long time) { first=last=time; }
    }

    synchronized void start() { if (dir!=null) touch(); }

    private Bucket touch() {
        long now=System.currentTimeMillis();
        long minute=now-now%60000;
        var previous=buckets.lastEntry();
        if (previous!=null && previous.getKey()<minute && now-previous.getValue().last<15000) {
            previous.getValue().last=minute;
            buckets.put(minute,new Bucket(minute));
        }
        var b=buckets.computeIfAbsent(minute,k->new Bucket(now));
        b.last=now;
        while (buckets.size()>65) buckets.pollFirstEntry();
        return b;
    }

    public synchronized void record(ProxyExchange x,boolean delivered) {
        if (dir==null) return;
        var b=touch();
        b.requests++;
        if(publisher!=null) {
            try { publisher.terminal(x.trail.finish(x,instance,b.last,delivered)); }
            catch(RuntimeException ignored) { publisher.missingTerminal(); }
        }
        switch (x.outcome) {
            case BLOCK -> b.blocked++;
            case ALERT -> b.alerts++;
            case LIMITED -> b.limited++;
            case BANNED -> b.banned++;
            case PASS -> { }
        }
        if (x.fallback) b.fallback++;
        if (delivered && x.partial+x.replaced+x.hidden>0) {
            b.masked++;
            b.partial+=x.partial;
            b.replaced+=x.replaced;
            b.hidden+=x.hidden;
        }
    }

    private synchronized List<Minute> snapshots() {
        touch();
        return buckets.entrySet().stream().map(entry->{
            var b=entry.getValue();
            return new Minute(site,instance,entry.getKey(),++seq,b.first,b.last,b.requests,b.blocked,
                    b.alerts,b.limited,b.banned,b.masked,b.partial,b.replaced,b.hidden,b.fallback);
        }).toList();
    }

    void flush() {
        if (dir==null) return;
        try {
            Files.createDirectories(dir);
            var batch=snapshots();
            for (var row:batch) {
                var file=dir.resolve(row.minute()+"-"+instance+".json");
                HotConfig.replace(file,json.writeValueAsBytes(row));
                synchronized (this) {
                    if (row.minute()<batch.getLast().minute()) buckets.remove(row.minute());
                }
            }
            long now=System.currentTimeMillis();
            if (now>=cleanup) {
                cleanup=now+60000;
                try (var files=Files.list(dir)) {
                    for (Path f:files.filter(p->p.getFileName().toString().matches("[0-9]{13}-[a-f0-9-]{36}\\.json"))
                            .sorted(Comparator.reverseOrder()).skip(1600).toList()) Files.deleteIfExists(f);
                }
            }
        } catch (Exception ignored) {
            org.slf4j.LoggerFactory.getLogger(SiteMetrics.class).warn("siteId={} 统计暂不可写",site);
        }
    }
}
