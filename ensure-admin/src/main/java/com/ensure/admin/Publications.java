package com.ensure.admin;

import com.ensure.proxy.config.HotConfig;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.util.*;
import static com.ensure.admin.Api.*;
import static com.ensure.admin.Catalog.*;

/** 单个 H2 文件仅由本进程管理。短事务先登记意图，文件替换不在数据库事务内。 */
@Service
class Publications {
    static final String OPEN="status in ('PENDING','WRITTEN','UNCONFIRMED')";
    private final Catalog catalog;
    private final JdbcTemplate db;
    private final Sources sources;
    private final TransactionTemplate tx;

    Publications(Catalog catalog,JdbcTemplate db,Sources sources,TransactionTemplate tx) {
        this.catalog=catalog; this.db=db; this.sources=sources; this.tx=tx;
    }

    Map<String,Object> get(String id) { return catalog.one("select * from publish_record where publish_id=?",id); }

    synchronized Map<String,Object> publish(String input,long version,String note,String actor,boolean rollback) {
        require(note!=null && !note.isBlank() && note.length()<=160,400,"NOTE_REQUIRED");
        var row=rollback ? catalog.revision(input) : catalog.draft(input);
        var site=catalog.source(siteId(row));
        var type=kind(row);
        var target=site.target(type);
        var head=catalog.head(site.id(),type);
        long base=(long)head.get("version");
        require(site.enabled() && site.config().rules().reloadEnabled(),409,"NOT_RELOADABLE");
        require(db.queryForObject("select count(*) from publish_record where site_id=? and config_type=? and "+OPEN,
                Long.class,site.id(),type.name())==0,409,"PUBLICATION_OPEN");
        if (rollback) {
            require(base==version,409,"CONFLICT");
            require(db.queryForObject("select count(*) from publish_record where revision_id=? and status<>'APPLIED'",
                    Long.class,input)==0,409,"NOT_APPLIED");
        }
        else {
            require((long)row.get("version")==version && (long)row.get("base_version")==base,409,"STALE_DRAFT");
            require((boolean)row.get("validated"),422,"VALIDATION_REQUIRED");
        }
        var old=catalog.disk(site,type);
        require(head.get("sha256").equals(HotConfig.hash(old)),409,"DISK_CHANGED");
        var receipt=sources.receipt(site,type);
        if (receipt!=null && receipt.live(now()))
            require(receipt.loadedVersion()==base && receipt.loadedSha256().equals(head.get("sha256")),409,"PROXY_DRIFT");
        require(!((Map<?,?>)catalog.diff(head,content(row)).get("changes")).isEmpty(),409,"NO_CHANGE");
        long max=db.queryForObject("select max(version) from config_revision where site_id=? and config_type=?",
                Long.class,site.id(),type.name());
        require(max<Long.MAX_VALUE,409,"VERSION_LIMIT");
        var data=catalog.next(content(row),max+1);
        var details=validate(site,type,data,old);
        var pid=id();
        tx.executeWithoutResult(status->{
            if (!rollback) require(db.update("delete from config_draft where draft_id=? and version=?",input,version)==1,
                    409,"CONFLICT");
            String revision=catalog.revision(site,type,data,details,rollback?(long)row.get("version"):base,actor,note);
            db.update("""
                    insert into publish_record(publish_id,site_id,config_type,revision_id,target_version,sha256,
                    previous_version,operation,status,created_at,actor,draft_id) values(?,?,?,?,?,?,?,?,'PENDING',?,?,?)
                    """,pid,site.id(),type.name(),revision,details.version(),HotConfig.hash(data),base,
                    rollback?"ROLLBACK":"PUBLISH",now(),actor,rollback?null:input);
        });
        try {
            // 第二次核对紧邻替换，绝不对目标文件做截断写。管理目录应只授予发布服务写权限。
            HotConfig.replace(target.resolveSibling(target.getFileName()+".previous"),old);
            if (!Arrays.equals(old,catalog.disk(site,type))) {
                finish(pid,"FAILED","DISK_CHANGED");
                return get(pid);
            }
            HotConfig.replace(target,data);
        } catch (Exception failed) {
            finish(pid,"FAILED","ATOMIC_WRITE_FAILED");
            return get(pid);
        }
        written(get(pid));
        return get(pid);
    }

    private void finish(String id,String state,String error) {
        db.update("update publish_record set status=?,error_code=? where publish_id=?",state,error,id);
    }

    private void written(Map<String,Object> row) {
        tx.executeWithoutResult(status->{
            db.update("update config_head set revision_id=? where site_id=? and config_type=?",
                    row.get("revision_id"),siteId(row),kind(row).name());
            finish((String)row.get("publish_id"),"WRITTEN",null);
        });
    }

    /** 每次启动及后续轮询均以磁盘和真实代理回执重新判定，不重放未知的写入。 */
    @Scheduled(fixedDelay=500)
    synchronized void reconcile() {
        if (db.queryForObject("select count(*) from managed_site",Long.class)==0) return;
        Map<String,Sources.Site> sites;
        try { sites=sources.read(); }
        catch (RuntimeException unavailable) {
            db.update("update publish_record set status='UNCONFIRMED' where status='WRITTEN' and created_at<?",now()-5000);
            return;
        }
        for (var site:sites.values()) {
            if (db.queryForObject("select count(*) from managed_site where site_id=? and source=?",Long.class,
                    site.id(),site.fingerprint())!=1) continue;
            for (var type:HotConfig.values()) {
                if (type.path(site.config())==null) continue;
                try { reconcile(site,type); }
                catch (Exception failure) {
                    org.slf4j.LoggerFactory.getLogger(Publications.class).warn("siteId={} type={} 核对暂不可用",site.id(),type);
                }
            }
        }
    }

    private void reconcile(Sources.Site site,HotConfig type) throws Exception {
        var ack=sources.receipt(site,type);
        var rows=db.queryForList("select * from publish_record where site_id=? and config_type=? and "+OPEN,
                site.id(),type.name());
        boolean live=ack!=null && ack.live(now());
        if (rows.isEmpty()) {
            if (live) db.update("""
                    update config_head set confirmed_version=? where site_id=? and config_type=?
                    and (confirmed_version is null or confirmed_version<>?)
                    and revision_id in (select revision_id from config_revision where version=? and sha256=?)
                    """,ack.loadedVersion(),site.id(),type.name(),ack.loadedVersion(),ack.loadedVersion(),ack.loadedSha256());
            return;
        }
        var row=rows.getFirst();
        String pid=(String)row.get("publish_id");
        String sha=(String)row.get("sha256");
        long version=(long)row.get("target_version");
        long created=(long)row.get("created_at");
        var prior=catalog.one("select * from config_revision where site_id=? and config_type=? and version=?",
                site.id(),type.name(),row.get("previous_version"));
        String disk=HotConfig.hash(catalog.disk(site,type));
        if ("PENDING".equals(row.get("status"))) {
            if (!sha.equals(disk)) {
                finish(pid,"FAILED",prior.get("sha256").equals(disk)?"INTERRUPTED":"DISK_CHANGED");
                return;
            }
            written(row);
        }
        if ("RESTORING".equals(row.get("error_code"))) {
            restore(site,type,pid,sha,prior,disk);
            return;
        }
        if (!disk.equals(sha)) {
            finish(pid,"UNCONFIRMED","DISK_CHANGED");
            return;
        }
        if (ack!=null && ack.attemptedAt()>=created && version==ack.lastAttemptVersion()
                && sha.equals(ack.lastAttemptSha256())) {
            if ("REJECTED".equals(ack.result()) && ack.loadedSha256().equals(prior.get("sha256"))
                    && ack.loadedVersion()==(long)row.get("previous_version")) {
                finish(pid,"UNCONFIRMED","RESTORING");
                restore(site,type,pid,sha,prior,disk);
                return;
            }
            if (live && "APPLIED".equals(ack.result()) && version==ack.loadedVersion() && sha.equals(ack.loadedSha256())) {
                tx.executeWithoutResult(status->{
                    db.update("update publish_record set status='APPLIED',applied_at=?,instance_id=?,error_code=null where publish_id=?",
                            ack.attemptedAt(),ack.instanceId(),pid);
                    db.update("update config_head set confirmed_version=? where site_id=? and config_type=?",
                            version,site.id(),type.name());
                });
                return;
            }
        }
        if (now()-created>5000 && !"UNCONFIRMED".equals(row.get("status"))) finish(pid,"UNCONFIRMED","NO_FRESH_ACK");
    }

    private void restore(Sources.Site site,HotConfig type,String pid,String sha,Map<String,Object> prior,String disk)
            throws Exception {
        if (disk.equals(sha)) {
            if (!sha.equals(HotConfig.hash(catalog.disk(site,type)))) return;
            HotConfig.replace(site.target(type),content(prior));
        } else if (!prior.get("sha256").equals(disk)) return;
        tx.executeWithoutResult(status->{
            db.update("update config_head set revision_id=? where site_id=? and config_type=?",
                    prior.get("revision_id"),site.id(),type.name());
            finish(pid,"REJECTED","PROXY_REJECTED");
        });
    }
}
