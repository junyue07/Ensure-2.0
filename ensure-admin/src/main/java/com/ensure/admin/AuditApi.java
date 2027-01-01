package com.ensure.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import static com.ensure.admin.Api.*;

@RestController
@RequestMapping("/api/admin/audit")
class AuditApi {
    private final AuditStore store;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    AuditApi(AuditStore store,JdbcTemplate db,ObjectMapper json){this.store=store;this.db=db;this.json=json;}

    private List<String> sites(String site) {
        var all=db.queryForList("select site_id from managed_site order by site_id",String.class);
        require(site==null || all.contains(site),404,"NOT_FOUND");
        return site==null?all:List.of(site);
    }

    @GetMapping("/status")
    Envelope status(HttpServletRequest req) {
        var data=new LinkedHashMap<String,Object>();
        for(String site:sites(req.getParameter("siteId")))data.put(site,store.state.get(site));
        return ok(req,data);
    }

    @GetMapping
    Envelope list(HttpServletRequest req,@RequestParam Map<String,String> q) {
        require(Set.of("siteId","from","to","view","waf","action","entity","cause","id","page","pageSize")
                .containsAll(q.keySet()),400,"INVALID_FILTER");
        int page=Integer.parseInt(q.getOrDefault("page","1")),size=Integer.parseInt(q.getOrDefault("pageSize","20"));
        long now=now(),end=Long.parseLong(q.getOrDefault("to",""+now)),start=Long.parseLong(q.getOrDefault("from",""+(end-3600000)));
        require(page>0&&page<=100000&&size>=1&&size<=100&&start>=0&&end>=start&&end-start<=86400000&&end<=now+60000,400,"RANGE");
        var ids=sites(q.get("siteId"));
        var args=new ArrayList<Object>(ids);
        String where=" from audit_request where site in ("+String.join(",",Collections.nCopies(ids.size(),"?"))+") and ended between ? and ?";
        if(ids.isEmpty())where=" from audit_request where false and ended between ? and ?";
        args.add(start);args.add(end);
        where+=switch(q.getOrDefault("view","all")){
            case "all" -> "";
            case "protection" -> " and waf<>'PASS'";
            case "blocked" -> " and waf='BLOCK'";
            case "masked" -> " and changes>0";
            case "fallback" -> " and fallback=true";
            default -> throw new Problem(400,"INVALID_FILTER");
        };
        if(q.containsKey("id")){
            UUID id=UUID.fromString(q.get("id"));
            require(id.toString().equalsIgnoreCase(q.get("id")),400,"INVALID_FILTER");
            where+=" and request_id=?";args.add(id);
        }
        if(q.containsKey("waf")){
            require(Set.of("PASS","ALERT","BLOCK","BANNED","LIMITED").contains(q.get("waf")),400,"INVALID_FILTER");
            where+=" and waf=?";args.add(q.get("waf"));
        }
        for(var tag:Map.of("action","actions","entity","entities","cause","causes").entrySet()){
            String value=q.get(tag.getKey());
            if(value==null)continue;
            require(value.matches("[A-Z_]{2,40}"),400,"INVALID_FILTER");
            where+=" and locate(?,"+tag.getValue()+")>0";args.add(","+value+",");
        }
        var stats=db.queryForMap("select count(*) total,coalesce(sum(changes),0) fields,"+
                "coalesce(sum(case when fallback then 1 else 0 end),0) fallbacks,"+
                "coalesce(sum(case when changes>0 then 1 else 0 end),0) masked,"+
                "coalesce(sum(case when waf='BLOCK' then 1 else 0 end),0) blocked"+where,args.toArray());
        args.add(size);args.add((page-1)*size);
        stats.put("items",db.queryForList("select request_id,site,ended,method,route,waf,disposition,status,duration,changes,fallback,failure,truncated"+
                where+" order by ended desc,request_id desc limit ? offset ?",args.toArray()));
        stats.put("from",start);stats.put("to",end);stats.put("page",page);stats.put("pageSize",size);
        return ok(req,stats);
    }

    @GetMapping("/{site}/{id}")
    Envelope detail(HttpServletRequest req,@PathVariable("site") String site,@PathVariable("id") UUID id) throws Exception {
        sites(site);
        var payload=db.queryForList("select payload from audit_request where site=? and request_id=?",String.class,site,id);
        require(!payload.isEmpty(),404,"NOT_FOUND");
        var row=json.readTree(payload.getFirst());
        var links=db.queryForList("""
            select publish_id,site_id,operation,previous_version,config_type,target_version,actor,applied_at,status,sha256,created_at,error_code from publish_record
            where site_id=? and status='APPLIED' and ((config_type='SECURITY_RULES' and target_version=?)
            or (config_type='MASKING_POLICIES' and target_version=?))
            """,site,row.path("rules").asLong(),row.path("policy").asLong());
        return ok(req,Map.of("trace",row,"publications",links));
    }
}
