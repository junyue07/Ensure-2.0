package example.education;

import java.nio.file.Path;
import java.util.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

@Component
@DependsOnDatabaseInitialization
class DemoData implements InitializingBean {
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    @Value("${education.fixture:default}") String fixture;
    @Value("${education.seed}") Path seed;
    @Value("${education.rebuild}") boolean rebuild;
    @Value("${spring.datasource.url}") String url;

    DemoData(JdbcTemplate db, TransactionTemplate transaction) {
        this.db = db;
        this.transaction = transaction;
    }

    @Override public void afterPropertiesSet() {
        transaction.executeWithoutResult(status -> populate());
    }

    private void populate() {
        var owners = db.queryForList("select application from installation", String.class);
        if (!owners.isEmpty()) {
            if (!owners.equals(List.of("education-v1"))) throw new IllegalStateException("未知数据库");
            if (!rebuild) return;
            // 仅在固定本地库中重置已标识的示例表，失败时整笔事务回滚。
            if (!url.equals("jdbc:h2:file:./local/education;TRACE_LEVEL_FILE=0")
                    || !db.queryForObject("select database_path()",String.class).replace('\\','/')
                        .equalsIgnoreCase(Path.of("local/education").toAbsolutePath().toString().replace('\\','/')))
                throw new IllegalStateException("禁止重建其他数据库");
            db.update("delete from membership");
            db.update("delete from students");
            db.update("delete from accounts");
            db.update("delete from projects");
            db.update("delete from notices");
            db.update("delete from installation");
        }
        try {
            Accounts.insert(db,seed);
        } catch (Exception invalid) {
            throw new IllegalStateException("请先初始化本地示例账户");
        }
        String[] remarks = {"林禾参与尚未公开的星河计划，联系邮箱为student@example.com。",
                "李晓峰就职于远山智能研究院。", "🧭星河计划已于上周向社会公开。",
                "星河计划去年已公开，星河计划今年再次展出。"};
        for (int i=1; i<=20; i++) {
            db.update("insert into students values(?,?,?,?,?,?,?,?,?,?)",i,
                    String.format(Locale.ROOT,i%2==1 ? "%010d" : "202300%06d", i),
                    i==1 ? "林禾" : "示例生"+i, "p"+i+"@example.com", "140000000"+String.format(Locale.ROOT,"%02d",i),
                    "远山智能研究院","计算机科学",2023,remarks[(i-1)%4],i==1 ? 1 : null);
        }
        project("P001","星河计划","星河计划已于上周向社会公开。",true);
        project("P002","云帆工程","项目云帆工程尚未公开。",false);
        project("P003","远舟工程","远舟工程定于下周首次向公众公开。",false);
        project("P004","晨曦计划","项目《晨曦计划》是否公开？暂未获得答复！",false);
        project("P005","云帆工程","项目云帆工程尚未公开。",false);
        project("P006","星河计划","星河计划已于上周向社会公开。",false);
        project("P007","岚图平台","岚图平台将于年底首次对外发布。",false);
        project("P008","溪桥实验","溪桥实验的发布情况仍待核实。",false);
        project("P009","春潮智算","春潮智算已在上月向社会公布。",true);
        project("P010","木棉专项","木棉专项目前仅内部传阅。",false);
        project("P011","山雀课题","山雀课题拟在下届年会上首次公开。",false);
        project("P012","暮光工程","暮光工程的公开情况暂无记录。",false);
        db.update("update projects set catalog_visible=true");
        db.update("insert into membership values(?,?,?)","P002",3,"研究员");
        db.update("insert into membership values(?,?,?)","P003",4,"协作员");
        // 仅在首次初始化时写入独立的虚构业务关系，网关不能根据域名推导成员资格。
        if ("education".equals(fixture)) {
            db.update("insert into membership values(?,?,?)","P002",1,"演示成员");
        } else if ("research".equals(fixture)) {
            db.update("update projects set published=false where project_id='P001'");
            db.update("update accounts set user_role='MEMBER' where id=2");
            db.update("update projects set description=? where project_id='P004'","项目《晨曦计划》是否公开？暂未获得答复。");
        }
        db.update("insert into notices values(?,?)",1,"中文公开课 SQL 与 JavaScript 教学 A+B");
        db.update("insert into installation values(?,?)", UUID.randomUUID(),"education-v1");
    }

    private void project(String id, String name, String description, boolean published) {
        db.update("insert into projects(project_id,title,leader,organization,description,published,status) values(?,?,?,?,?,?,?)",
                id,name,"林禾","远山智能研究院",description,published,"在研");
    }
}
