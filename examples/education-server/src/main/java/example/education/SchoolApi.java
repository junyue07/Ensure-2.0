package example.education;

import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.*;

@RestController
class SchoolApi implements WebMvcConfigurer, HandlerInterceptor {
    record Result(int code, String message, Object data) {
        static Result ok(Object data) { return new Result(200,"success",data); }
    }
    record Login(String username, String password) {
        @Override public String toString() { return "Login[redacted]"; }
    }
    static class Failure extends RuntimeException {
        final int code;
        Failure(int code) { this.code=code; }
    }
    private final JdbcTemplate db;
    private final AtomicLong visits = new AtomicLong();
    private final String key;
    private final int ttl;
    @Value("${education.catalog:false}") boolean catalog;

    SchoolApi(JdbcTemplate db, @Value("${education.ttl}") int ttl,
              @Value("${education.internal-key}") String path, @Value("${server.address}") String address)
            throws IOException {
        this.db=db;
        this.ttl=ttl;
        key = path.isBlank() ? null : Files.readString(Path.of(path)).strip();
        if (ttl < 1 || ttl > 86400 || key != null && (!key.matches("[A-Za-z0-9_-]{43}")
                || !"127.0.0.1".equals(address))) throw new IllegalStateException("本地服务配置错误");
    }

    @Override public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/api/**");
    }

    @Override public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        visits.incrementAndGet();
        response.setHeader("Cache-Control","private, no-store");
        return true;
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Result> error(Exception ex) {
        int code = ex instanceof Failure f ? f.code : ex instanceof org.springframework.dao.DataAccessException ? 500 : 400;
        return ResponseEntity.status(code).body(new Result(code,code==401 ? "authentication required" : "request failed",null));
    }

    @GetMapping("/health")
    Result health() {
        return Result.ok(Map.of("requests",visits.get(),"dataset",db.queryForObject("select dataset_id from installation",String.class)));
    }

    @PostMapping(value="/api/auth/login", consumes="application/json")
    Result login(@RequestBody Login form, HttpServletRequest request) {
        if (request.getHeader("Origin") != null && !"same-origin".equals(request.getHeader("Sec-Fetch-Site")))
            throw new Failure(403);
        if (form.username()==null || form.password()==null || form.username().length()>64 || form.password().length()>128)
            throw new Failure(401);
        var user = Accounts.authenticate(db,form.username(),form.password());
        if (user==null) throw new Failure(401);
        var old=request.getSession(false);
        if (old!=null) old.invalidate();
        var session=request.getSession(true);
        session.setMaxInactiveInterval(ttl);
        session.setAttribute("user",user);
        session.setAttribute("binding",UUID.randomUUID().toString());
        session.setAttribute("csrf",UUID.randomUUID().toString());
        return Result.ok(Map.of("user",user,"csrf",session.getAttribute("csrf")));
    }

    Accounts.User user(HttpServletRequest request) {
        var session=request.getSession(false);
        if (session==null || !(session.getAttribute("user") instanceof Accounts.User user)) throw new Failure(401);
        if (!catalog) return user;
        // 每次回源查询当前角色。禁用递增版本号，重新启用也不能复活旧会话。
        var active = db.query("select user_role from accounts where id=? and enabled and revision=?",
                (rs,n) -> new Accounts.User(user.id(),user.username(),rs.getString(1),user.revision()),
                user.id(),user.revision());
        if (active.isEmpty()) throw new Failure(401);
        return active.getFirst();
    }

    @GetMapping("/api/auth/me")
    Result me(HttpServletRequest request) { return Result.ok(user(request)); }

    @PostMapping("/api/auth/logout")
    Result logout(HttpServletRequest request) {
        user(request);
        var session=request.getSession(false);
        if (!session.getAttribute("csrf").equals(request.getHeader("X-CSRF"))) throw new Failure(403);
        session.invalidate();
        return Result.ok(null);
    }

    // 内部读取入口没有模拟用户，不接受浏览器会话或用户身份头。
    private void internal(HttpServletRequest request) {
        if (catalog) throw new Failure(403);
        service(request);
        if (!request.getMethod().equals("GET") || request.getHeader("Cookie")!=null) throw new Failure(403);
    }

    void service(HttpServletRequest request) {
        var values=Collections.list(request.getHeaders("X-Upstream-Key"));
        if (key==null || !"127.0.0.1".equals(request.getRemoteAddr()) || values.size()!=1
                || request.getHeader("Authorization")!=null || !MessageDigest.isEqual(key.getBytes(StandardCharsets.US_ASCII),
                values.getFirst().getBytes(StandardCharsets.US_ASCII))) throw new Failure(403);
    }

    private int offset(int page,int size,String keyword) {
        if (size<1 || size>8 || page<1 || page>1000 || keyword.length()>100) throw new Failure(400);
        return (page-1)*size;
    }

    Result students(Integer owner,int page,int size,String keyword) {
        return Result.ok(db.query("""
                select * from students where (? is null or owner_id=?) and locate(?,full_name)>0
                order by id limit ? offset ?
                """, (rs,n)->Map.of("id",rs.getInt("id"),"studentId",rs.getString("student_id"),
                "name",rs.getString("full_name"),"email",rs.getString("email"),"phone",rs.getString("phone"),
                "profile",Map.of("college",rs.getString("college"),"major",rs.getString("major"),"grade",rs.getInt("grade")),
                "remark",rs.getString("remark")),owner,owner,keyword,size,offset(page,size,keyword)));
    }

    Integer owner(Accounts.User user) {
        return switch(user.role()) {
            case "TEACHER","ADMIN" -> null;
            case "STUDENT" -> user.id();
            default -> throw new Failure(403);
        };
    }

    @GetMapping({"/api/students","/api/students/search"})
    Result studentList(HttpServletRequest request,@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="4") int size,@RequestParam(defaultValue="") String keyword) {
        return students(owner(user(request)),page,size,keyword);
    }

    @GetMapping("/api/internal/students")
    Result studentFeed(HttpServletRequest request,@RequestParam(defaultValue="1") int page,
                       @RequestParam(defaultValue="4") int size) {
        internal(request);
        return students(null,page,size,"");
    }

    @GetMapping("/api/students/{id}")
    Result student(HttpServletRequest request,@PathVariable int id) {
        var owner=owner(user(request));
        if (id<1) throw new Failure(400);
        var rows=db.queryForList("select id,student_id,full_name,email,phone,college,major,grade,remark from students where id=? and (? is null or owner_id=?)",id,owner,owner);
        if (rows.isEmpty()) throw new Failure(403);
        return Result.ok(rows.getFirst());
    }

    // 列表只投影一次项目名称（在描述内），详情的独立标题只对客户会话开放。
    private Result projects(boolean all,int uid,int page,int size,String keyword,String order) {
        if (!Set.of("asc","desc").contains(order)) throw new Failure(400);
        return Result.ok(db.query("""
                select project_id,description from projects p where
                (? or published or exists(select 1 from membership m where m.project_id=p.project_id and m.user_id=?))
                and locate(?,title)>0 order by case when ? then project_id end desc,project_id limit ? offset ?
                """,(rs,n)->Map.of("projectId",rs.getString(1),"description",rs.getString(2)),
                all,uid,keyword,order.equals("desc"),size,offset(page,size,keyword)));
    }

    @GetMapping({"${education.list-path:/api/research/projects}","/api/research/projects/search"})
    Result projectList(HttpServletRequest request,@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="4") int size,@RequestParam(defaultValue="") String keyword,
            @RequestParam(defaultValue="asc") String order) {
        var u=user(request);
        return projects(u.admin(),u.id(),page,size,keyword,order);
    }

    @GetMapping("/api/internal/projects")
    Result projectFeed(HttpServletRequest request,@RequestParam(defaultValue="1") int page,
            @RequestParam(defaultValue="4") int size,@RequestParam(defaultValue="asc") String order) {
        internal(request);
        return projects(true,0,page,size,"",order);
    }

    private boolean member(Accounts.User u,String id) {
        if (!id.matches("P[0-9]{3}")) throw new Failure(400);
        return u.admin() || db.queryForObject("select count(*) from membership where project_id=? and user_id=?",
                Integer.class,id,u.id())>0;
    }

    @GetMapping("/api/research/projects/{id}")
    Result project(HttpServletRequest request,@PathVariable String id) {
        var rows=db.queryForList("select * from projects where project_id=? and (published or ?)",id,member(user(request),id));
        if (rows.isEmpty()) throw new Failure(403);
        return Result.ok(rows.getFirst());
    }

    @GetMapping("/api/research/projects/{id}/members")
    Result members(HttpServletRequest request,@PathVariable String id) {
        if (!member(user(request),id)) throw new Failure(403);
        return Result.ok(db.queryForList("select username,member_role from accounts join membership on id=user_id where project_id=?",id));
    }

    @GetMapping("/api/notices")
    Result notices(HttpServletRequest request,@RequestParam(defaultValue="") String keyword,
                   @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="4") int size) {
        user(request);
        return Result.ok(db.queryForList("select * from notices where locate(?,title)>0 order by id limit ? offset ?",
                keyword,size,offset(page,size,keyword)));
    }
}
