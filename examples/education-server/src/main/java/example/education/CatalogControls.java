package example.education;

import jakarta.servlet.http.*;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

/** 仅在独立演示库开启，只能改变预定虚构记录。需要服务凭据、客户管理员会话和 CSRF。 */
@RestController
@ConditionalOnProperty(name={"education.catalog","education.demo-controls"},havingValue="true")
class CatalogControls {
    private final SchoolApi school;
    private final JdbcTemplate db;

    CatalogControls(SchoolApi school,JdbcTemplate db,@Value("${spring.datasource.url}") String url) {
        if (!"jdbc:h2:file:./local/catalog;TRACE_LEVEL_FILE=0".equals(url)) throw new IllegalStateException("仅限隔离演示库");
        this.school=school;
        this.db=db;
    }

    @ExceptionHandler(SchoolApi.Failure.class)
    ResponseEntity<Void> denied() { return ResponseEntity.status(403).build(); }

    @PostMapping("/internal/demo/{operation}")
    @Transactional
    Map<String,Boolean> change(HttpServletRequest req,HttpServletResponse res,@PathVariable String operation) {
        res.setHeader("Cache-Control","no-store");
        school.service(req);
        if (!school.user(req).admin() || !req.getSession(false).getAttribute("csrf").equals(req.getHeader("X-CSRF")))
            throw new SchoolApi.Failure(403);
        switch (operation) {
            case "join" -> db.update("insert into membership values(?,?,?)","P002",1,"演示成员");
            case "leave" -> db.update("delete from membership where project_id=? and user_id=? and member_role=?","P002",1,"演示成员");
            case "retract","publish" -> db.update("update projects set published=? where project_id=?",operation.equals("publish"),"P001");
            case "announce","withdraw" -> db.update("update projects set published=? where project_id in (?,?,?)",
                    operation.equals("announce"),"P002","P003","P004");
            case "disable","enable" -> db.update("update accounts set enabled=?,revision=revision+1 where id=? and enabled<>?",
                    operation.equals("enable"),1,operation.equals("enable"));
            case "revoke","restore" -> db.update("update accounts set user_role=? where id=?",operation.equals("restore")?"STUDENT":"NONE",1);
            default -> throw new SchoolApi.Failure(403);
        }
        return Map.of("ok",true);
    }
}
