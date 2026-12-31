package example.education;

import static example.education.SchoolApi.*;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.json.JsonMapper;
import jakarta.servlet.http.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;

/** 客户目录只授予经网关展示的资格，不改变原有详情、成员列表等接口的权限。 */
@RestController
@ConditionalOnProperty(name="education.catalog",havingValue="true")
class CatalogApi {
    private final SchoolApi school;
    private final JdbcTemplate db;
    private final LongAdder queries = new LongAdder();
    private final LongAdder batches = new LongAdder();
    private static final Set<String> READERS = Set.of("ADMIN","MEMBER","TEACHER","STUDENT");
    private static final ObjectMapper JSON = JsonMapper.builder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    CatalogApi(SchoolApi school, JdbcTemplate db) {
        this.school=school;
        this.db=db;
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<Result> failed(Exception ex) {
        int code = ex instanceof Failure f ? f.code : ex instanceof IOException ? 400 : 500;
        return ResponseEntity.status(code).cacheControl(CacheControl.noStore()).body(new Result(code,"request denied",null));
    }

    private Accounts.User principal(HttpServletRequest req,HttpServletResponse res) {
        res.setHeader("Cache-Control","private, no-store");
        school.service(req);
        String[] cookies = Collections.list(req.getHeaders("Cookie")).toArray(String[]::new);
        if (cookies.length!=1 || !cookies[0].matches("SCHOOL=[A-Za-z0-9_-]{16,128}")) throw new Failure(401);
        var user=school.user(req);
        if (!READERS.contains(user.role())) throw new Failure(403);
        return user;
    }

    private String binding(HttpServletRequest req, Accounts.User user) {
        return user.id()+":"+req.getSession(false).getAttribute("binding");
    }

    @GetMapping("${education.catalog-path:/api/catalog/projects}")
    Result projects(HttpServletRequest req,HttpServletResponse res,@RequestParam(defaultValue="1") int page,
                    @RequestParam(defaultValue="4") int size,@RequestParam(defaultValue="asc") String order) {
        var user=principal(req,res);
        if (page<1 || page>1000 || size<1 || size>8 || !Set.of("asc","desc").contains(order)) throw new Failure(400);
        res.setHeader("X-Resource-Binding",binding(req,user));
        return Result.ok(db.query("""
                select project_id,description from projects where catalog_visible
                order by case when ? then project_id end desc,project_id limit ? offset ?
                """,(rs,n)->Map.of("projectId",rs.getString(1),"description",rs.getString(2)),
                order.equals("desc"),size,(page-1)*size));
    }

    @GetMapping("/api/catalog/students")
    Result students(HttpServletRequest req,HttpServletResponse res,@RequestParam(defaultValue="1") int page,
                    @RequestParam(defaultValue="4") int size) {
        var user=principal(req,res);
        res.setHeader("X-Resource-Binding",binding(req,user));
        return school.students(school.owner(user),page,size,"");
    }

    record Grant(String resourceId, boolean published, boolean member, boolean canView, boolean canViewPlaintext) {}

    @PostMapping(value="/internal/security/authorize",consumes="application/json")
    Map<String,Object> authorize(HttpServletRequest req,HttpServletResponse res) throws IOException {
        queries.increment();
        var user=principal(req,res);
        var bytes=req.getInputStream().readNBytes(4097);
        if (bytes.length>4096) throw new Failure(413);
        var body=JSON.readTree(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString());
        if (body==null || !body.isObject() || body.size()!=3 || !"VIEW".equals(body.path("action").textValue())
                || !body.path("resourceIds").isArray() || body.get("resourceIds").size()>8) throw new Failure(400);
        boolean projects="PROJECT".equals(body.path("resourceType").textValue());
        if (!projects && !"STUDENT".equals(body.path("resourceType").textValue())) throw new Failure(400);
        var ids=new LinkedHashSet<String>();
        for (var node:body.get("resourceIds")) {
            if (!node.isTextual() || !node.textValue().matches(projects ? "P[0-9]{3}" : "[1-9][0-9]{0,8}")
                    || !ids.add(node.textValue())) throw new Failure(400);
        }
        String requestId=req.getHeader("X-Request-Id");
        if (requestId==null || !requestId.matches("[a-f0-9-]{36}")) throw new Failure(400);
        Integer owner = projects ? null : school.owner(user);
        var grants = ids.isEmpty() ? List.<Grant>of() : grants(user,projects,owner,ids);
        if (grants.size()!=ids.size()) throw new Failure(403);
        var permissions = user.admin() ? List.of("education.read","project.read","education.full")
                : List.of("education.read","project.read");
        return Map.of("requestId",requestId,"binding",binding(req,user),
                "subject",Map.of("userId",String.valueOf(user.id()),"roles",List.of(user.role()),"permissions",permissions),
                "resources",grants);
    }

    // 仅占位符数量随批次变化，所有 ID 均通过参数绑定。再次检查可见性，拒绝中途撤权。
    private List<Grant> grants(Accounts.User user,boolean projects,Integer owner,Set<String> ids) {
        batches.increment();
        String marks=String.join(",",Collections.nCopies(ids.size(),"?"));
        List<Object> args=new ArrayList<>();
        if (projects) {
            args.add(user.id());
            args.addAll(ids);
            return db.query("""
                    select p.project_id,p.published,m.user_id is not null as belongs from projects p
                    left join membership m on m.project_id=p.project_id and m.user_id=?
                    where p.catalog_visible and p.project_id in (
                    """+marks+") order by p.project_id desc",(rs,n)-> {
                boolean member=rs.getBoolean(3), published=rs.getBoolean(2);
                return new Grant(rs.getString(1),published,member,true,user.admin() || member || published);
            },args.toArray());
        }
        args.add(owner);
        args.add(owner);
        ids.forEach(id->args.add(Integer.valueOf(id)));
        return db.query("select id from students where (? is null or owner_id=?) and id in ("+marks+")",
                (rs,n)->new Grant(rs.getString(1),false,false,true,user.admin()),args.toArray());
    }

    @GetMapping("/internal/security/counts")
    Map<String,Long> counts(HttpServletRequest request,HttpServletResponse response) {
        if (!principal(request,response).admin()) throw new Failure(403);
        return Map.of("calls",queries.sum(),"batches",batches.sum());
    }
}
