package com.ensure.proxy.config;

import java.util.*;

/** 跨进程白名单。只序列化可审计的分类、受控配置标识和计数。 */
public record AuditRow(UUID id,String site,UUID instance,long started,long ended,long duration,
        String method,String route,int status,boolean delivered,String disposition,
        String waf,long rules,List<Hit> hits,int omittedHits,String forwarding,int upstream,
        String authMode,String auth,long authMs,String scene,long policy,
        int partial,int replaced,int hidden,boolean fallback,String failure,
        Set<String> causes,Set<String> types,Set<String> actions,int fields,List<Field> details) {
    public static final int MAX_BYTES=32768;
    public record Hit(String id,String type,String action) {}
    public record Field(String path,int ordinal,boolean member,boolean published,boolean allowed,
                        String action,String cause,List<Entity> entities,int omitted) {}
    public record Entity(String type,String source,String state,String action,String policy,String basis) {}
    public record Health(UUID instance,long seq,long updated,long dropped,long failed,long expired,long truncated) {}
    public AuditRow withDetails(List<Field> kept) {
        return new AuditRow(id,site,instance,started,ended,duration,method,route,status,delivered,disposition,
                waf,rules,hits,omittedHits,forwarding,upstream,authMode,auth,authMs,scene,policy,partial,replaced,
                hidden,fallback,failure,causes,types,actions,fields,kept);
    }
    public int changes(){return partial+replaced+hidden;}
}
