package com.ensure.admin;

import com.ensure.proxy.config.AuditRow;
import com.fasterxml.jackson.databind.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@Component
class AuditStore {
    record Sync(long last,long heartbeat,long dropped,long failures,long expired,long gaps,long invalid,
                long recovered,long truncated,int pending,boolean error) {}
    final Map<String,Sync> state=new ConcurrentHashMap<>();
    private final JdbcTemplate db;
    private final Sources sources;
    private final TransactionTemplate tx;
    private final ObjectMapper json=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(com.fasterxml.jackson.core.JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
    private final long started=Api.now();
    static final long TTL=26*3600000L;

    AuditStore(JdbcTemplate db,Sources sources,PlatformTransactionManager manager) {
        this.db=db;this.sources=sources;tx=new TransactionTemplate(manager);
    }

    @Scheduled(fixedDelay=2000,scheduler="metricsScheduler")
    void collect() {
        for(String site:db.queryForList("select site_id from managed_site",String.class)){
            try { state.put(site,sync(site,sources.status.resolve(site).resolve("audit"))); }
            catch(Exception failure) {
                state.compute(site,(k,s)->s==null ? new Sync(0,0,0,0,0,0,0,0,0,0,true):
                        new Sync(s.last,s.heartbeat,s.dropped,s.failures,s.expired,s.gaps,s.invalid,s.recovered,s.truncated,s.pending,true));
            }
        }
    }

    Sync sync(String site,Path dir) throws IOException {
        long now=Api.now(),oldest=now-TTL;
        db.update("delete from audit_request where site=? and ended<?",site,oldest);
        db.update("delete from audit_segment where site=? and imported<?",site,oldest);
        if(!Files.isDirectory(dir,LinkOption.NOFOLLOW_LINKS))return new Sync(0,0,0,0,0,0,0,0,0,0,false);
        var known=new HashSet<>(db.queryForList("select filename from audit_segment where site=?",String.class,site));
        long dropped=0,failed=0,expired=0,last=0,invalid=0,gaps=0,truncated=0;
        int pending=0,budget=16;
        var seqs=new HashMap<String,Set<Long>>();
        var high=new HashMap<String,Long>();
        List<Path> paths;
        try(var stream=Files.list(dir)){paths=stream.sorted().toList();}
        for(Path file:paths){
            String name=file.getFileName().toString();
            if(!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS))continue;
            if(name.endsWith(".state")){
                try{
                    if(Files.size(file)>1024)throw new IOException();
                    var h=json.readValue(Files.readAllBytes(file),AuditRow.Health.class);
                    if(!name.equals(h.instance()+".state"))throw new IOException();
                    last=Math.max(last,h.updated());dropped+=h.dropped();failed+=h.failed();
                    truncated+=h.truncated();expired+=h.expired();high.put(h.instance().toString(),h.seq());
                }catch(Exception bad){invalid++;}
                continue;
            }
            if(!name.endsWith(".jsonl"))continue;
            if(!name.matches("[0-9]{13}-[a-f0-9-]{36}-[0-9]{1,16}\\.jsonl")){invalid++;continue;}
            String instance=name.substring(14,50);
            long seq=Long.parseLong(name.substring(51,name.length()-6));
            seqs.computeIfAbsent(instance,k->new HashSet<>()).add(seq);
            high.merge(instance,seq,Math::max);
            if(known.contains(name))continue;
            if(Files.size(file)>1100000){invalid++;continue;}
            if(budget--<=0){pending++;continue;}
            byte[] bytes=Files.readAllBytes(file);
            // 分段游标和全部有效请求同事务提交，异常行不影响同段其余行。
            tx.executeWithoutResult(status->ingest(site,instance,name,bytes,now));
        }
        for(var entry:high.entrySet())gaps+=Math.max(0,entry.getValue()-seqs.getOrDefault(entry.getKey(),Set.of()).size());
        var counts=db.queryForMap("select coalesce(sum(invalid),0) bad,coalesce(sum(recovered),0) recovered from audit_segment where site=?",site);
        return new Sync(now,last,dropped,failed,expired,gaps,invalid+((Number)counts.get("bad")).longValue(),
                ((Number)counts.get("recovered")).longValue(),truncated,pending,false);
    }

    private void ingest(String site,String instance,String name,byte[] bytes,long now) {
        int bad=0,recovered=0,begin=0,lines=0;
        for(int i=0;i<bytes.length;i++){
            if(bytes[i]!=10)continue;
            int start=begin;begin=i+1;
            if(++lines>32 || i-start>AuditRow.MAX_BYTES){bad++;continue;}
            AuditRow row;
            String payload;
            try{
                row=json.readValue(bytes,start,i-start,AuditRow.class);
                if(row.started()<0 || row.duration()<0 || row.fields()<row.details().size() ||
                        row.partial()<0 || row.hidden()<0 || row.replaced()<0 ||
                        row.details().stream().anyMatch(field->field.path()==null || field.entities().size()>4) ||
                        !site.equals(row.site()) || !instance.equals(row.instance().toString()) || row.id()==null
                        || row.ended()>now+60000 || row.ended()<now-TTL || row.hits().size()>12 || row.details().size()>48
                        || row.causes()==null || row.types()==null || row.actions()==null
                        || row.method()==null || row.method().length()>10 || row.disposition()==null || row.disposition().length()>32
                        || row.waf()!=null && row.waf().length()>16 || row.failure()!=null && row.failure().length()>64
                        || tags(row.actions()).length()>256 || tags(row.types()).length()>512 || tags(row.causes()).length()>2048
                        || row.route()!=null && (row.route().length()>1024 || row.route().contains("?")))
                    throw new IOException();
                payload=json.writeValueAsString(row);
                if(payload.length()>32768)throw new IOException();
            }catch(Exception malformed){bad++;continue;}
            if(db.queryForObject("select count(*) from audit_request where request_id=?",Integer.class,row.id())!=0)continue;
            db.update("insert into audit_request values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                    row.id(),site,row.ended(),row.started(),row.method(),row.route(),row.status(),row.duration(),
                    row.disposition(),row.waf(),row.changes(),row.fallback(),row.failure(),tags(row.actions()),
                    tags(row.types()),tags(row.causes()),row.fields()-row.details().size(),payload);
            if(row.ended()<started || now-row.ended()>10000)recovered++;
        }
        db.update("insert into audit_segment values(?,?,?,?,?)",site,name,now,bad+(begin<bytes.length?1:0),recovered);
    }
    private static String tags(Set<String> values){return ","+String.join(",",values)+",";}
}
