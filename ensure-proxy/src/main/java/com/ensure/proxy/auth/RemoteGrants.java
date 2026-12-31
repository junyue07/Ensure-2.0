package com.ensure.proxy.auth;

import com.ensure.engine.masking.*;
import com.ensure.proxy.config.*;
import com.ensure.proxy.exception.ProxyFailure;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import static com.ensure.proxy.exception.ProxyFailure.Error.*;

/** 纯授权契约。只接受本次原始记录、会话绑定值和请求 ID 一致的整批授权。 */
public final class RemoteGrants {
    private RemoteGrants() {}
    public record Query(RemoteConfig.Type resourceType,String action,List<String> resourceIds) {
        public Query { resourceIds=List.copyOf(resourceIds); }
    }
    public record Subject(String userId,List<String> roles,List<String> permissions) {
        public Subject {
            roles=List.copyOf(roles);
            permissions=List.copyOf(permissions);
            if (!userId.matches("[a-zA-Z0-9_-]{1,64}") || roles.isEmpty()) throw new IllegalArgumentException();
            for (var group:List.of(roles,permissions)) {
                if (group.size()>64 || Set.copyOf(group).size()!=group.size()
                        || group.stream().anyMatch(s->!s.matches("[a-zA-Z0-9_.-]{1,64}"))) throw new IllegalArgumentException();
            }
        }
    }
    public record Grant(String resourceId,boolean published,boolean member,boolean canView,boolean canViewPlaintext) {}
    public record Answer(String requestId,String binding,Subject subject,List<Grant> resources) {
        public Answer { resources=List.copyOf(resources); }
        @Override public String toString() { return "Answer[redacted]"; }
    }

    public static Query query(RemoteConfig.Route route,JsonNode root,int maximum) {
        var data=root.path("data");
        if (!data.isArray() || data.size()>maximum) throw new ProxyFailure(GRANT_INVALID);
        var ids=new LinkedHashSet<String>();
        for (var row:data) {
            var node=row.path(route.idField());
            if (!(node.isTextual() || node.isIntegralNumber()) || !node.asText().matches("[a-zA-Z0-9_-]{1,64}")
                    || !ids.add(node.asText())) throw new ProxyFailure(GRANT_INVALID);
        }
        return new Query(route.resourceType(),route.scene().name(),List.copyOf(ids));
    }

    public static AuthorizationContextProvider bind(RemoteConfig.Route route, Query query, String requestId,
                                                     String binding, Answer answer) {
        var subject=answer.subject();
        if (!requestId.equals(answer.requestId()) || !binding.equals(answer.binding())
                || !binding.startsWith(subject.userId()+":") || answer.resources().size()!=query.resourceIds().size())
            throw new ProxyFailure(GRANT_INVALID);
        var permissions=Set.copyOf(subject.permissions());
        if (!permissions.contains("education.read")) throw new ProxyFailure(GRANT_DENIED);
        var byId=new HashMap<String,Grant>();
        for (var grant:answer.resources()) {
            if (byId.put(grant.resourceId(),grant)!=null) throw new ProxyFailure(GRANT_INVALID);
        }
        if (!byId.keySet().equals(Set.copyOf(query.resourceIds()))) throw new ProxyFailure(GRANT_INVALID);
        var contexts=new HashMap<String,AccessContext>();
        boolean project=route.resourceType()==RemoteConfig.Type.PROJECT;
        for (int index=0;index<query.resourceIds().size();index++) {
            var id=query.resourceIds().get(index);
            var grant=byId.get(id);
            if (!grant.canView()) throw new ProxyFailure(GRANT_DENIED);
            if (!project && (grant.member() || grant.published())) throw new ProxyFailure(GRANT_INVALID);
            boolean full=grant.canViewPlaintext() && (permissions.contains("education.full")
                    || project && (grant.published() || grant.member() && permissions.contains("project.read")));
            contexts.put(Integer.toString(index),new AccessContext(true,id,project?id:"",grant.member(),
                    grant.published(),route.scene(),permissions,true,true,full));
        }
        var immutable=Map.copyOf(contexts);
        return (rid,path,pointer)->{
            if (!requestId.equals(rid)) return AccessContext.ANONYMOUS;
            if (pointer.isEmpty() && immutable.isEmpty())
                return new AccessContext(true,"empty","",false,false,route.scene(),permissions,true,false,false);
            var parts=pointer.split("/",4);
            return parts.length==4 && parts[1].equals("data") ? immutable.getOrDefault(parts[2],AccessContext.ANONYMOUS)
                    : AccessContext.ANONYMOUS;
        };
    }
}
