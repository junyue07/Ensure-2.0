package com.ensure.proxy.audit;

import com.ensure.contracts.*;
import com.ensure.engine.masking.*;
import com.ensure.proxy.config.AuditRow;
import com.ensure.proxy.context.ProxyExchange;
import java.util.*;
import static com.ensure.proxy.config.AuditRow.*;

/** 仅接收可信模板和分类。异步队列中不保留 exchange、授权对象、文本或实体区间。 */
public final class RequestTrail implements PolicyBasedFieldProcessor.Observer {
    private final long start=System.currentTimeMillis();
    public volatile String route,auth,mode,scene,error,stage;
    public volatile boolean checked,attempted;
    public volatile int upstream;
    public volatile long authMs=-1;
    private final List<Hit> hits=new ArrayList<>();
    private final List<Field> details=new ArrayList<>();
    private final Set<String> types=new TreeSet<>(),actions=new TreeSet<>(),causes=new TreeSet<>();
    private int hitCount,fields;
    public synchronized void hit(String id,String type,String action) {
        if (++hitCount<=12) hits.add(new Hit(id,type,action));
    }

    @Override public synchronized void field(TextCandidate item, AccessContext access, MaskAction action,
            String reason,List<PolicyBasedFieldProcessor.Trace> traces) {
        fields++;
        scene=access.scene().name();
        if (!access.canReadRecord()) auth="RECORD_DENIED";
        else if (auth==null) auth="ALLOWED";
        actions.add(action.name());
        causes.add(reason);
        var entities=new ArrayList<Entity>();
        for(var t:traces) {
            var e=t.entity();
            types.add(e.type().name());
            if(entities.size()<4) entities.add(new Entity(e.type().name(),e.detectionSource().name(),
                    e.project()==null?null:e.project().state().name(),t.action().name(),t.policy(),t.basis()));
        }
        int slot=details.size();
        if(slot>=48) {
            if (!exception(reason)) return;
            for(int i=slot-1;i>=0;i--) if(!exception(details.get(i).cause())) {slot=i;break;}
            if(slot>=48)return;
        }
        String path=item.configuredPath();
        int marker=path.indexOf("/*"), ordinal=0;
        if(marker>=0) {
            String index=item.fieldPath().substring(marker+1).split("/",2)[0];
            if(index.matches("[0-9]{1,7}")) ordinal=Integer.parseInt(index)+1;
        }
        var f=new Field(path,ordinal,access.projectMember(),access.published(),access.fieldAllowed(),action.name(),
                reason,List.copyOf(entities),traces.size()-entities.size());
        if(slot==details.size()) details.add(f); else details.set(slot,f);
    }
    private static boolean exception(String reason) {
        return !Set.of("DENIED","RECORD_DENIED","STRICT","EMPTY","FIELD_HIDDEN","POLICY").contains(reason);
    }

    public synchronized AuditRow finish(ProxyExchange x,UUID instance,long ended,boolean delivered) {
        if(error!=null) causes.add(error);
        if(x.outcome==ProxyExchange.Outcome.LIMITED) causes.add("RATE_LIMITED");
        if(x.outcome==ProxyExchange.Outcome.BANNED) causes.add("BANNED");
        if(x.fallback && stage!=null && error!=null) causes.add(stage);
        String failure=null;
        if(x.fallback) {
            failure=error!=null ? error : causes.stream().filter(RequestTrail::exception).findFirst().orElse("PROTECTION");
        }
        int count=x.partial+x.replaced+x.hidden;
        String disposition=!delivered?"UNDELIVERED":x.outcome==ProxyExchange.Outcome.BLOCK?"BLOCK":
                x.outcome==ProxyExchange.Outcome.BANNED||x.outcome==ProxyExchange.Outcome.LIMITED?x.outcome.name():
                error!=null?"ERROR":count>0?"MASKED":upstream>0?"RELAYED":"LOCAL";
        return new AuditRow(UUID.fromString(x.requestId),x.siteId,instance,start,ended,
                (System.nanoTime()-x.startNanos)/1_000_000,
                Set.of("GET","POST","PUT","PATCH","DELETE","HEAD","OPTIONS").contains(x.method)?x.method:"OTHER",
                route,x.responseStatus,delivered,disposition,checked?x.outcome.name():null,
                checked&&x.snapshot!=null?x.snapshot.active().rules().version():0,List.copyOf(hits),hitCount-hits.size(),
                upstream>0?"RECEIVED":attempted?"ATTEMPTED":"NOT_ATTEMPTED",upstream,mode,auth,authMs,scene,
                x.snapshot!=null && x.snapshot.masking()!=null && fields>0 ? x.snapshot.masking().version():0,
                delivered?x.partial:0,delivered?x.replaced:0,delivered?x.hidden:0,x.fallback,failure,
                Set.copyOf(causes),Set.copyOf(types),Set.copyOf(actions),fields,List.copyOf(details));
    }
}
