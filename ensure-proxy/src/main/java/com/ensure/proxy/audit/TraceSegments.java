package com.ensure.proxy.audit;

import com.ensure.proxy.config.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

/** 由原审计消费者独占。每个已封口分段不可变，管理端不读取临时文件。 */
public final class TraceSegments {
    private final ObjectMapper mapper=new ObjectMapper();
    private final Path dir;
    private final UUID instance;
    private final ByteArrayOutputStream pending=new ByteArrayOutputStream();
    private long sequence,failed,truncated,expired,nextFlush,nextHealth;
    private int rows;
    final LongAdder dropped=new LongAdder();

    public TraceSegments(Path dir,UUID instance){this.dir=dir;this.instance=instance;}

    void append(AuditRow row) {
        try {
            var bytes=mapper.writeValueAsBytes(row);
            var details=row.details();
            while(bytes.length>AuditRow.MAX_BYTES && !details.isEmpty()){
                details=details.subList(0,details.size()/2);
                bytes=mapper.writeValueAsBytes(row.withDetails(details));
            }
            if(bytes.length>AuditRow.MAX_BYTES){failed++;return;}
            if(details.size()<row.fields() || row.omittedHits()>0 || details.stream().anyMatch(f->f.omitted()>0))truncated++;
            pending.write(bytes);
            pending.write(10);
            rows++;
        } catch(Exception invalid){failed++;}
    }

    // 在取下一条之前检查批量上限，轮询空闲期也会封段。
    void flush(boolean closing) {
        long now=System.currentTimeMillis();
        if(!closing && rows<32 && now<nextFlush)return;
        nextFlush=now+500;
        try {
            Files.createDirectories(dir);
            if(rows>0){
                var file=dir.resolve(now+"-"+instance+"-"+(++sequence)+".jsonl");
                HotConfig.replace(file,pending.toByteArray());
            }
            if(closing || rows>0 || now>=nextHealth){
                if(closing || now>=nextHealth || sequence%8==0) prune(now);
                HotConfig.replace(dir.resolve(instance+".state"),mapper.writeValueAsBytes(health()));
                nextHealth=now+5000;
            }
        } catch(Exception failure){
            failed+=Math.max(1,rows);
        } finally { rows=0;pending.reset(); }
    }

    AuditRow.Health health(){
        return new AuditRow.Health(instance,sequence,System.currentTimeMillis(),dropped.sum(),failed,expired,truncated);
    }

    private void prune(long now) throws IOException {
        long bytes=0;
        int count=0;
        try(var files=Files.list(dir)){
            for(Path f:files.sorted(Comparator.reverseOrder()).toList()){
                String name=f.getFileName().toString();
                if(!Files.isRegularFile(f,LinkOption.NOFOLLOW_LINKS))continue;
                boolean old=Files.getLastModifiedTime(f).toMillis()<now-26*3600000L;
                if(name.matches("[a-f0-9-]{36}\\.state") && old) Files.deleteIfExists(f);
                if(!name.matches("[0-9]{13}-[a-f0-9-]{36}-[0-9]+\\.jsonl"))continue;
                bytes+=Files.size(f);
                if((old || ++count>2048 || bytes>64L*1024*1024) && Files.deleteIfExists(f))expired++;
            }
        }
    }
}
