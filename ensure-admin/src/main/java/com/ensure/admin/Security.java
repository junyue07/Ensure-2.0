package com.ensure.admin;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.context.annotation.*;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.context.*;
import org.springframework.security.web.csrf.*;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import static com.ensure.admin.Api.*;

@Configuration
class Security {
    static final org.springframework.security.authorization.AuthorityAuthorizationManager<
            org.springframework.security.web.access.intercept.RequestAuthorizationContext> AUDIT =
            org.springframework.security.authorization.AuthorityAuthorizationManager.hasAuthority("AUDIT_READ");
    private final ObjectMapper json;
    private final JdbcTemplate db;
    private final Accounts accounts;
    private final HttpSessionSecurityContextRepository sessions=new HttpSessionSecurityContextRepository();

    Security(ObjectMapper json,JdbcTemplate db,Accounts accounts) {
        this.json=json;
        this.db=db;
        this.accounts=accounts;
    }

    private void reject(HttpServletRequest req,HttpServletResponse res,int status,String code) throws IOException {
        res.setStatus(status);
        res.setContentType("application/json;charset=UTF-8");
        json.writeValue(res.getOutputStream(),reply(req,status,code,null));
    }

    @Bean SecurityFilterChain console(HttpSecurity http) throws Exception {
        return http.securityMatcher("/api/admin/**")
                .securityContext(s->s.securityContextRepository(sessions))
                .requestCache(c->c.disable()).logout(l->l.disable())
                .addFilterBefore(new RequestGuard(),CsrfFilter.class)
                .authorizeHttpRequests(r->r
                        .requestMatchers(HttpMethod.GET,"/api/admin/auth/csrf").permitAll()
                        .requestMatchers(HttpMethod.POST,"/api/admin/auth/login").permitAll()
                        .requestMatchers("/api/admin/audit","/api/admin/audit/**").access(AUDIT)
                        .requestMatchers("/api/admin/lab/**").hasAuthority("LAB_ANALYZE")
                        .requestMatchers("/api/admin/users","/api/admin/users/**").hasAuthority("ADMIN_MANAGE")
                        .requestMatchers("/api/admin/auth/**").authenticated()
                        .requestMatchers(HttpMethod.GET,"/api/admin/**").hasAuthority("CONFIG_READ")
                        .requestMatchers("/api/admin/drafts/*/publish").hasAuthority("CONFIG_PUBLISH")
                        .requestMatchers("/api/admin/revisions/*/rollback").hasAuthority("CONFIG_ROLLBACK")
                        .anyRequest().hasAuthority("CONFIG_EDIT"))
                .exceptionHandling(e->e.authenticationEntryPoint((q,s,t)->reject(q,s,401,"UNAUTHENTICATED"))
                        .accessDeniedHandler((q,s,t)->{
                            boolean csrf=t instanceof CsrfException;
                            boolean anonymous=q.getAttribute("who")==null && !q.getRequestURI().endsWith("/auth/login");
                            reject(q,s,anonymous?401:403,anonymous?"UNAUTHENTICATED":csrf?"CSRF":"FORBIDDEN");
                        })).build();
    }

    void signIn(HttpServletRequest req,HttpServletResponse res, Accounts.Principal user) {
        var auth=org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                user,null,user.permissions().stream().map(org.springframework.security.core.authority.SimpleGrantedAuthority::new).toList());
        req.getSession();
        req.changeSessionId();
        new HttpSessionCsrfTokenRepository().saveToken(null,req,res);
        var context=SecurityContextHolder.createEmptyContext();
        context.setAuthentication(auth);
        SecurityContextHolder.setContext(context);
        sessions.saveContext(context,req,res);
        req.setAttribute("who",user);
    }

    /** 仅记录服务端生成的标识和允许的操作分类，不把 URI、查询串或提交内容写入审计。 */
    private final class RequestGuard extends OncePerRequestFilter {
        @Override protected void doFilterInternal(HttpServletRequest q,HttpServletResponse s,FilterChain chain)
                throws ServletException,IOException {
            var rid=id();
            q.setAttribute("rid",rid);
            s.setHeader("X-Request-Id",rid);
            s.setHeader("Cache-Control","no-store");
            var auth=SecurityContextHolder.getContext().getAuthentication();
            try {
                if (auth!=null && auth.getPrincipal() instanceof Accounts.Principal user) {
                    q.setAttribute("who",user);
                    if (!accounts.current(user)) {
                        q.getSession().invalidate();
                        SecurityContextHolder.clearContext();
                        reject(q,s,401,"UNAUTHENTICATED");
                        return;
                    }
                }
                if (q.getContentLengthLong()>600000) { reject(q,s,413,"TOO_LARGE"); return; }
                chain.doFilter(q,s);
            } catch (org.springframework.dao.DataAccessException failure) {
                if (!s.isCommitted()) reject(q,s,503,"DATABASE_UNAVAILABLE");
            } finally {
                var actor=(Accounts.Principal)q.getAttribute("who");
                String path=q.getRequestURI();
                String operation="OTHER";
                for (String part:path.split("/")) {
                    if (java.util.Set.of("login","logout","password","users","import","drafts","publish","rollback",
                            "audit","analyze","validate","sites","overview","operations","publications","revisions","configs","status","me","diff","csrf")
                            .contains(part)) operation=part;
                }
                try {
                    String method=q.getMethod().matches("GET|POST|PUT|DELETE|HEAD|OPTIONS|PATCH") ? q.getMethod() : "OTHER";
                    db.update("insert into admin_operation_log(admin_id,username,operation,object_id,site_id,result,created_at,request_id,summary) values(?,?,?,?,?,?,?,?,?)",
                            actor==null?null:actor.id(),actor==null?null:actor.username(),method+" "+operation,
                            q.getAttribute("object"),q.getAttribute("site"),s.getStatus(),now(),rid,q.getAttribute("summary"));
                } catch (RuntimeException unavailable) { logger.warn("管理审计写入失败"); }
            }
        }
    }
}
