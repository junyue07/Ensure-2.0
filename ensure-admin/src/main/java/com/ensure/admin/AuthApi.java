package com.ensure.admin;

import jakarta.servlet.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import java.util.Map;
import static com.ensure.admin.Api.*;

@RestController
@RequestMapping("/api/admin")
class AuthApi {
    private final Accounts accounts;
    private final Security security;
    AuthApi(Accounts accounts,Security security) { this.accounts=accounts; this.security=security; }

    record Login(String username,String password) {}
    record Password(String currentPassword,String newPassword) {}
    record Create(String username,String displayName,Accounts.Role role,String password) {}
    record Edit(Boolean enabled,Accounts.Role role,long version) {}

    @GetMapping("/auth/csrf") Envelope csrf(HttpServletRequest req,CsrfToken token) {
        return ok(req,Map.of("header",token.getHeaderName(),"token",token.getToken()));
    }
    @PostMapping("/auth/login") Envelope login(HttpServletRequest req,HttpServletResponse res,@RequestBody Login login) {
        var who=accounts.login(login.username(),login.password());
        security.signIn(req,res,who);
        return me(req);
    }
    @GetMapping("/auth/me") Envelope me(HttpServletRequest req) {
        var who=(Accounts.Principal)req.getAttribute("who");
        return ok(req,Map.of("user",who,"permissions",who.permissions()));
    }
    @PostMapping("/auth/logout") Envelope logout(HttpServletRequest req) {
        req.getSession().invalidate();
        SecurityContextHolder.clearContext();
        return ok(req,null);
    }
    @PutMapping("/auth/password") Envelope password(HttpServletRequest req,@RequestBody Password change) {
        accounts.password((Accounts.Principal)req.getAttribute("who"),change.currentPassword(),change.newPassword());
        return logout(req);
    }
    @PostMapping("/users") Envelope create(HttpServletRequest req,@RequestBody Create user) {
        accounts.create(user.username(),user.displayName(),user.role(),user.password());
        req.setAttribute("object",user.username());
        return ok(req,null);
    }
    @PutMapping("/users/{id}") Envelope update(HttpServletRequest req,@PathVariable("id") long id,@RequestBody Edit edit) {
        require(edit.enabled()!=null,400,"INVALID_ACCOUNT");
        req.setAttribute("object",Long.toString(id));
        accounts.change(id,edit.enabled(),edit.role(),edit.version());
        return ok(req,null);
    }
}
