package com.ensure.admin;

import com.ensure.proxy.config.HotConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;
import static com.ensure.admin.Api.*;
import static java.nio.charset.StandardCharsets.UTF_8;

@Service
class Catalog {
    static final String HEAD="""
            select r.*,h.confirmed_version from config_head h join config_revision r on h.revision_id=r.revision_id
            where h.site_id=? and h.config_type=?
            """;
    static final String SUMMARY="revision_id,site_id,config_type,version,sha256,source_version,created_at,actor,note,item_count";
    private final Sources sources;
    private final JdbcTemplate db;
    private final ObjectMapper mapper;

    Catalog(Sources sources,JdbcTemplate db,ObjectMapper mapper) {
        this.sources=sources; this.db=db; this.mapper=mapper;
    }

    Map<String,Object> one(String query,Object... args) {
        var rows=db.queryForList(query,args);
        require(rows.size()==1,404,"NOT_FOUND");
        return rows.getFirst();
    }

    Sources.Site source(String id) {
        var known=one("select source from managed_site where site_id=?",id);
        var site=sources.read().get(id);
        require(site!=null && site.fingerprint().equals(known.get("source")),409,"SOURCE_CHANGED");
        return site;
    }

    static HotConfig kind(Map<String,Object> row) { return HotConfig.valueOf((String)row.get("config_type")); }
    static byte[] content(Map<String,Object> row) { return ((String)row.get("content")).getBytes(UTF_8); }
    static String siteId(Map<String,Object> row) { return (String)row.get("site_id"); }
    static Map<String,Object> summary(Map<String,Object> row) {
        var filtered=new LinkedHashMap<>(row);
        filtered.remove("content");
        return filtered;
    }

    static HotConfig.Details validate(Sources.Site site,HotConfig type,byte[] data,byte[] previous) {
        try { return type.validate(data,site.config(),previous); }
        catch (Exception invalid) { throw new Problem(422,"INVALID_CONFIG"); }
    }

    byte[] disk(Sources.Site site,HotConfig type) {
        try { return HotConfig.read(sources.allowed(site.target(type))); }
        catch (Exception failed) { throw new Problem(409,"DISK_UNAVAILABLE"); }
    }

    String revision(Sources.Site site,HotConfig type,byte[] data,HotConfig.Details details,
                    Long from,String actor,String note) {
        String rid=id();
        db.update("insert into config_revision values(?,?,?,?,?,?,?,?,?,?,?)",rid,site.id(),type.name(),details.version(),
                new String(data,UTF_8),HotConfig.hash(data),from,now(),actor,note,details.count());
        return rid;
    }

    /** 首次导入保存精确原文和摘要。遇到已登记站点的配置漂移，拒绝覆盖历史。 */
    @Transactional
    public int importAll(String actor) {
        var entries=sources.read();
        require(!entries.isEmpty(),400,"NO_SOURCES");
        int imported=0;
        for (var site:entries.values()) {
            var config=site.config();
            var known=db.queryForList("select source from managed_site where site_id=?",site.id());
            if (known.isEmpty()) {
                db.update("""
                        insert into managed_site(site_id,name,enabled,domains,upstream,auth_mode,ai,source,routes,created_at,updated_at)
                        values(?,?,?,?,?,?,?,?,?,?,?)
                        """,site.id(),site.name(),site.enabled(),String.join(",",site.domains()),config.origin(),site.mode(),
                        config.ai().enabled(),site.fingerprint(),String.join(",",new TreeSet<>(config.responsePolicy().routes().keySet())),now(),now());
                imported++;
            } else require(site.fingerprint().equals(known.getFirst().get("source")),409,"SITE_CONFLICT");
            for (var type:HotConfig.values()) {
                if (type.path(config)==null) continue;
                var data=disk(site,type);
                var details=validate(site,type,data,null);
                if (!known.isEmpty()) {
                    require(HotConfig.hash(data).equals(head(site.id(),type).get("sha256")),409,"DISK_CHANGED");
                    continue;
                }
                var rid=revision(site,type,data,details,null,actor,"IMPORT");
                db.update("insert into config_head(site_id,config_type,revision_id) values(?,?,?)",site.id(),type.name(),rid);
            }
        }
        return imported;
    }

    Map<String,Object> head(String site,HotConfig type) { return one(HEAD,site,type.name()); }
    Map<String,Object> draft(String id) { return one("select * from config_draft where draft_id=?",id); }
    Map<String,Object> revision(String id) { return one("select * from config_revision where revision_id=?",id); }

    Map<String,Object> status(String siteId,HotConfig type) {
        var head=head(siteId,type);
        var data=summary(head);
        data.put("labEnabled",System.getenv("ENSURE_LAB_KEY_FILE") != null);
        data.put("matchesDisk",false);
        data.put("state","UNKNOWN");
        try {
            var site=source(siteId);
            var disk=disk(site,type);
            data.put("diskSha256",HotConfig.hash(disk));
            data.put("matchesDisk",head.get("sha256").equals(data.get("diskSha256")));
            var receipt=sources.receipt(site,type);
            if (receipt!=null) {
                data.put("updatedAt",receipt.updatedAt());
                if (receipt.live(now())) {
                    data.put("state","ONLINE");
                    data.put("receipt",receipt);
                }
            }
            data.put("diskVersion",HotConfig.object(disk).get("version"));
        } catch (Exception unavailable) { data.put("sourceError","CHECK_SOURCE"); }
        return data;
    }

    List<Map<String,Object>> statuses(String site) {
        return db.queryForList("select config_type from config_head where site_id=? order by config_type",String.class,site)
                .stream().map(type->status(site,HotConfig.valueOf(type))).toList();
    }

    Map<String,Object> create(String site,HotConfig type,String who) {
        require(type!=null,400,"INVALID_TYPE");
        var head=head(site,type);
        String id=id();
        db.update("insert into config_draft values(?,?,?,?,?,?,false,?,?,?,?,1)",id,site,type.name(),
                head.get("content"),head.get("version"),head.get("sha256"),now(),now(),who,who);
        return draft(id);
    }

    Map<String,Object> edit(String id,long version,String text,String who,boolean validateOnly) {
        var row=draft(id);
        var site=source(siteId(row));
        var type=kind(row);
        var head=head(site.id(),type);
        require(row.get("base_version").equals(head.get("version")),409,"STALE_DRAFT");
        require(text!=null && text.length()<=HotConfig.LIMIT,422,"INVALID_CONFIG");
        var bytes=text.getBytes(UTF_8);
        var details=validate(site,type,bytes,null);
        require(details.version()==(long)head.get("version"),409,"VERSION_MANAGED");
        if (validateOnly) {
            var next=next(bytes,(long)head.get("version")+1);
            validate(site,type,next,content(head));
        }
        require(db.update("""
                update config_draft set content=?,sha256=?,validated=?,actor=?,updated_at=?,version=version+1
                where draft_id=? and version=?
                """,text,HotConfig.hash(bytes),validateOnly,who,now(),id,version)==1,409,"CONFLICT");
        return draft(id);
    }

    byte[] next(byte[] data,long version) {
        try { return mapper.writeValueAsBytes(HotConfig.object(data).put("version",version)); }
        catch (Exception invalid) { throw new Problem(422,"INVALID_CONFIG"); }
    }

    Map<String,Object> diff(Map<String,Object> current,byte[] proposed) {
        try {
            var before=HotConfig.object(content(current));
            var after=HotConfig.object(proposed);
            before.remove("version");
            after.remove("version");
            var keys=new TreeSet<String>();
            before.fieldNames().forEachRemaining(keys::add);
            after.fieldNames().forEachRemaining(keys::add);
            var changes=new LinkedHashMap<String,JsonNode[]>();
            for (var key:keys) if (!Objects.equals(before.get(key),after.get(key)))
                changes.put(key,new JsonNode[]{before.get(key),after.get(key)});
            return Map.of("base",summary(current),"changes",changes);
        } catch (Exception invalid) { throw new Problem(422,"INVALID_CONFIG"); }
    }
}
