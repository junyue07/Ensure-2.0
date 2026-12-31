package com.ensure.admin;

import com.ensure.proxy.config.HotConfig;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static com.ensure.admin.Api.*;
import static com.ensure.admin.Catalog.*;

@RestController
@RequestMapping("/api/admin")
class ConsoleApi {
    private final Catalog catalog;
    private final Publications publications;
    private final JdbcTemplate db;
    private final long started=now();

    ConsoleApi(Catalog catalog,Publications publications,JdbcTemplate db) {
        this.catalog=catalog; this.publications=publications; this.db=db;
    }
    record NewDraft(HotConfig type) {}
    record Edit(long version,String content) {}
    record Version(long version) {}
    record Publish(long version,String note) {}

    private String actor(HttpServletRequest r) { return ((Accounts.Principal)r.getAttribute("who")).username(); }
    private void audit(HttpServletRequest r,String site,String object) {
        r.setAttribute("site",site);
        r.setAttribute("object",object);
    }
    private Envelope page(HttpServletRequest r,String columns,String table,String sort,String site) {
        int index=Integer.parseInt(Objects.requireNonNullElse(r.getParameter("page"),"1"));
        int size=Integer.parseInt(Objects.requireNonNullElse(r.getParameter("pageSize"),"20"));
        require(index>=1 && index<=100000 && size>=1 && size<=100 && r.getParameter("sort")==null,400,"PAGINATION");
        // 表、列和排序均为内部常量，HTTP 只提供参数化条件。
        String from=" from "+table+(site==null?"":" where site_id=?");
        Object[] params=site==null?new Object[0]:new Object[]{site};
        var total=db.queryForObject("select count(*)"+from,Long.class,params);
        var rows=db.queryForList("select "+columns+from+" order by "+sort+" limit "+size+" offset "+(index-1)*size,params);
        return ok(r,Map.of("items",rows,"total",total,"page",index,"pageSize",size));
    }

    @GetMapping("/users") Envelope users(HttpServletRequest r) {
        return page(r,"id,username,display_name,enabled,role,version,last_login_at","admin_user","id",null);
    }
    @PostMapping("/config/import") Envelope importSites(HttpServletRequest r) {
        return ok(r,Map.of("imported",catalog.importAll(actor(r))));
    }
    @GetMapping("/sites") Envelope sites(HttpServletRequest r) {
        return page(r,"*","managed_site","site_id",null);
    }
    @GetMapping("/sites/{site}") Envelope site(HttpServletRequest r,@PathVariable("site") String site) {
        return ok(r,catalog.one("select * from managed_site where site_id=?",site));
    }
    @GetMapping({"/sites/{site}/configs","/sites/{site}/status"})
    Envelope configs(HttpServletRequest r,@PathVariable("site") String site) {
        var result=catalog.statuses(site);
        require(!result.isEmpty(),404,"NOT_FOUND");
        return ok(r,result);
    }
    @GetMapping("/sites/{site}/configs/{type}")
    Envelope config(HttpServletRequest r,@PathVariable("site") String site,@PathVariable("type") HotConfig type) {
        return ok(r,catalog.status(site,type));
    }
    @PostMapping("/sites/{site}/drafts")
    Envelope create(HttpServletRequest r,@PathVariable("site") String site,@RequestBody NewDraft form) {
        var row=catalog.create(site,form.type(),actor(r));
        audit(r,site,(String)row.get("draft_id"));
        return ok(r,row);
    }
    @GetMapping("/sites/{site}/drafts") Envelope drafts(HttpServletRequest r,@PathVariable("site") String site) {
        return page(r,"draft_id,site_id,config_type,base_version,sha256,validated,actor,updated_at,version",
                "config_draft","updated_at desc",site);
    }
    @GetMapping("/drafts/{id}") Envelope draft(HttpServletRequest r,@PathVariable("id") String id) {
        return ok(r,catalog.draft(id));
    }
    @PutMapping("/drafts/{id}") Envelope save(HttpServletRequest r,@PathVariable("id") String id,@RequestBody Edit form) {
        audit(r,siteId(catalog.draft(id)),id);
        return ok(r,catalog.edit(id,form.version(),form.content(),actor(r),false));
    }
    @DeleteMapping("/drafts/{id}") Envelope delete(HttpServletRequest r,@PathVariable("id") String id,
                                                    @RequestParam("version") long version) {
        audit(r,siteId(catalog.draft(id)),id);
        require(db.update("delete from config_draft where draft_id=? and version=?",id,version)==1,409,"CONFLICT");
        return ok(r,null);
    }
    @PostMapping("/drafts/{id}/validate")
    Envelope validate(HttpServletRequest r,@PathVariable("id") String id,@RequestBody Version form) {
        var draft=catalog.draft(id);
        audit(r,siteId(draft),id);
        return ok(r,catalog.edit(id,form.version(),(String)draft.get("content"),actor(r),true));
    }
    @GetMapping("/drafts/{id}/diff") Envelope diff(HttpServletRequest r,@PathVariable("id") String id) {
        var row=catalog.draft(id);
        return ok(r,catalog.diff(catalog.head(siteId(row),kind(row)),content(row)));
    }
    @GetMapping("/sites/{site}/revisions")
    Envelope revisions(HttpServletRequest r,@PathVariable("site") String site) {
        return page(r,SUMMARY,"config_revision","created_at desc,revision_id",site);
    }
    @GetMapping("/revisions/{id}") Envelope history(HttpServletRequest r,@PathVariable("id") String id) {
        return ok(r,catalog.revision(id));
    }
    @PostMapping("/drafts/{id}/publish")
    ResponseEntity<Envelope> publish(HttpServletRequest r,@PathVariable("id") String id,@RequestBody Publish form) {
        return submit(r,id,form,false);
    }
    @PostMapping("/revisions/{id}/rollback")
    ResponseEntity<Envelope> rollback(HttpServletRequest r,@PathVariable("id") String id,@RequestBody Publish form) {
        return submit(r,id,form,true);
    }
    private ResponseEntity<Envelope> submit(HttpServletRequest r,String id,Publish form,boolean rollback) {
        audit(r,siteId(rollback?catalog.revision(id):catalog.draft(id)),id);
        var row=publications.publish(id,form.version(),form.note(),actor(r),rollback);
        r.setAttribute("summary",row.get("publish_id"));
        if ("FAILED".equals(row.get("status")))
            return ResponseEntity.status(503).body(reply(r,503,"WRITE_FAILED",row));
        return ResponseEntity.accepted().body(reply(r,202,"AWAITING_PROXY",row));
    }
    @GetMapping("/publications") Envelope publications(HttpServletRequest r) {
        return page(r,"*","publish_record","created_at desc",r.getParameter("siteId"));
    }
    @GetMapping("/publications/{id}") Envelope publication(HttpServletRequest r,@PathVariable("id") String id) {
        return ok(r,publications.get(id));
    }
    @GetMapping("/operations") Envelope operations(HttpServletRequest r) {
        return page(r,"*","admin_operation_log","id desc",r.getParameter("siteId"));
    }
    @GetMapping({"/overview","/system/status"}) Envelope overview(HttpServletRequest r) {
        var ids=db.queryForList("select site_id from managed_site order by site_id",String.class);
        var configs=new TreeMap<String,Object>();
        ids.forEach(s->configs.put(s,catalog.statuses(s)));
        return ok(r,Map.of("startedAt",started,"database","UP","siteCount",ids.size(),"configs",configs,
                "pending",db.queryForObject("select count(*) from publish_record where "+Publications.OPEN,Long.class),
                "latest",db.queryForList("select * from publish_record order by created_at desc limit 5"),
                "failures",db.queryForList("select * from publish_record where status in ('FAILED','REJECTED') order by created_at desc limit 5")));
    }
}
