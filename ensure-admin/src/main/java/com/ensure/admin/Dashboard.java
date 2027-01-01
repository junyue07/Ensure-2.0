package com.ensure.admin;

import com.ensure.proxy.config.*;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

@RestController
class Dashboard {
    private final JdbcTemplate db;
    private final Sources sources;
    private final Set<String> errors=ConcurrentHashMap.newKeySet();
    private final Set<Path> completed=new HashSet<>();

    Dashboard(JdbcTemplate db,Sources sources) { this.db=db; this.sources=sources; }

    // 每个实例每分钟只有一行，迟到的旧快照和重复读取不参与累加。
    void merge(Minute m) {
        var args=new Object[]{m.site(),m.instance(),m.minute()};
        var previous=db.queryForList("select seq from site_minute where site_id=? and instance_id=? and bucket=?",Long.class,args);
        if (!previous.isEmpty() && previous.getFirst()>=m.seq()) return;
        db.update("merge into site_minute key(site_id,bucket,instance_id) values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                m.site(),m.instance(),m.minute(),m.seq(),m.first(),m.last(),m.requests(),m.blocked(),
                m.alerts(),m.limited(),m.banned(),m.masked(),m.partial(),m.replaced(),m.hidden(),m.fallback());
    }

    @Scheduled(fixedDelay=3000, scheduler="metricsScheduler")
    void collect() {
        long now=Api.now();
        long oldest=now-26*3600000L;
        db.update("delete from site_minute where bucket<?",oldest);
        var retained=new HashSet<Path>();
        for (var site:db.queryForList("select site_id from managed_site",String.class)) {
            Path dir=sources.status.resolve(site).resolve("minutes");
            if (!Files.isDirectory(dir)) continue;
            boolean invalid=false;
            try (var files=Files.newDirectoryStream(dir,"*.json")) {
                for (var f:files) {
                    retained.add(f);
                    if (completed.contains(f)) continue;
                    try {
                        var m=AuthConfig.decode(HotConfig.read(f),Minute.class);
                        if (!m.site().equals(site) || m.last()>now+5000 ||
                            !f.getFileName().toString().equals(m.minute()+"-"+m.instance()+".json"))
                            throw new IllegalArgumentException();
                        if (m.minute()>=oldest) merge(m);
                        if (m.last()==m.minute()+60000 || m.last()<now-120000) completed.add(f);
                    } catch (Exception failed) { invalid=true; }
                }
            } catch (Exception failed) { invalid=true; }
            if (invalid) errors.add(site); else errors.remove(site);
        }
        completed.retainAll(retained);
    }

    record Counts(long requests,long blocked,long alerts,long limited,long banned,long masked,
                  long partial,long replaced,long hidden,long fallback) {
        Counts plus(Counts b) {
            return new Counts(requests+b.requests,blocked+b.blocked,alerts+b.alerts,limited+b.limited,
                    banned+b.banned,masked+b.masked,partial+b.partial,replaced+b.replaced,hidden+b.hidden,fallback+b.fallback);
        }
    }

    record Point(long time,Counts counts,boolean partial) {}
    record Site(String id,Counts counts,int covered,long first,long last,String state) {}
    record Report(String range,int width,long start,long cutoff,long collectedAt,Counts summary,
                  List<Point> trend,List<Site> sites) {}

    @GetMapping("/api/admin/dashboard")
    Api.Envelope dashboard(HttpServletRequest req,@RequestParam(name="range",defaultValue="15m") String range,
                           @RequestParam(name="siteId",required=false) String site) {
        return Api.ok(req,report(range,site,Api.now()));
    }

    private static Counts sum(Counts a,Counts b) { return a==null?b:b==null?a:a.plus(b); }

    Report report(String range,String selected,long now) {
        int size=switch(range) {
            case "15m" -> 15;
            case "1h" -> 60;
            case "24h" -> 1440;
            default -> throw new Api.Problem(400,"INVALID_RANGE");
        };
        long start=now-now%60000-(size-1)*60000L;
        var ids=db.queryForList("select site_id from managed_site order by site_id",String.class);
        if (selected!=null) {
            Api.require(ids.contains(selected),404,"NOT_FOUND");
            ids=List.of(selected);
        }
        var points=new Counts[size];
        var incomplete=new boolean[size];
        var sites=new ArrayList<Site>();
        Counts total=null;
        long collected=0;
        for (String id:ids) {
            var rows=db.query("""
                    select bucket,first_ms,last_ms,requests,blocked,alerts,limited,banned,masked,
                    partial_count,replaced,hidden,fallback from site_minute
                    where site_id=? and bucket between ? and ? order by bucket,first_ms
                    """,(rs,i)->new Row(rs.getLong(1),rs.getLong(2),rs.getLong(3),
                    new Counts(rs.getLong(4),rs.getLong(5),rs.getLong(6),rs.getLong(7),rs.getLong(8),
                    rs.getLong(9),rs.getLong(10),rs.getLong(11),rs.getLong(12),rs.getLong(13))),id,start,now);
            Counts site=null;
            var ends=new long[size];
            for (var row:rows) {
                int i=(int)((row.bucket-start)/60000);
                incomplete[i]|=row.first>Math.max(row.bucket,ends[i]);
                ends[i]=Math.max(row.last,ends[i]);
                points[i]=sum(points[i],row.counts);
                site=sum(site,row.counts);
            }
            int covered=0;
            long last=0;
            for(int i=0;i<size;i++) {
                if (ends[i]>0) covered++;
                last=Math.max(last,ends[i]);
                incomplete[i]|=ends[i]<(i==size-1?now-15000:start+(i+1)*60000);
            }
            String state=errors.contains(id)?"ERROR":site==null?"MISSING":now-last>15000?"STALE":"FRESH";
            sites.add(new Site(id,site,covered,rows.isEmpty()?0:rows.getFirst().first,last,state));
            collected=Math.max(collected,last);
            total=sum(total,site);
        }
        var trend=new ArrayList<Point>();
        for(int i=0;i<size;i++) trend.add(new Point(start+60000L*i,points[i],incomplete[i]));
        return new Report(range,60000,start,now,collected,total,trend,sites);
    }

    private record Row(long bucket,long first,long last,Counts counts) {}
}
