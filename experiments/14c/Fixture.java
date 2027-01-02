import java.io.*;
import java.nio.file.*;
import java.nio.charset.StandardCharsets;
import java.sql.*;
import java.util.Base64;

/** 只在本次隔离库上导入与恢复。Hikari 空闲连接全部释放后才可独占打开本地文件。 */
public class Fixture {
    public static void main(String[] args) throws Exception {
        var root = Path.of("").toRealPath();
        if (!root.endsWith(Path.of("runtime/14c/lab/education")) ||
                !Files.exists(root.resolve("local/catalog.mv.db"))) throw new IOException("隔离目录不符");
        try (var db = DriverManager.getConnection("jdbc:h2:file:./local/catalog;IFEXISTS=TRUE;TRACE_LEVEL_FILE=0","school","")) {
            db.setAutoCommit(false);
            try (var q = db.createStatement()) {
                var rs = q.executeQuery("select count(*) from installation where application='education-v1'");
                if (!rs.next() || rs.getInt(1)!=1) throw new IOException("非隔离演示库");
                int expected = switch(args[0]) {
                    case "publish" -> q.executeUpdate("update projects set published=true where project_id between 'P100' and 'P159' and published=false");
                    case "restore" -> q.executeUpdate("delete from projects where project_id between 'P100' and 'P159'");
                    case "remove" -> q.executeUpdate("delete from projects where project_id='P099'");
                    case "insert","sample" -> insert(db,args[0].equals("sample"));
                    default -> throw new IOException("未知操作");
                };
                if (expected != (args[0].equals("remove") || args[0].equals("sample") ? 1 : 60))
                    throw new IOException("行数不符");
                db.commit();
            }
        }
    }

    static int insert(Connection db,boolean sample) throws Exception {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.US_ASCII));
        try (var stmt=db.prepareStatement("insert into projects(project_id,description,published,catalog_visible) values(?,?,false,true)")) {
            int n=0;
            for (String s; (s=input.readLine())!=null;) {
                String[] row=s.split(" ");
                if(!row[0].equals(sample?"P099":"P"+(100+n))) throw new IOException("资源 ID 错误");
                stmt.setString(1,row[0]);
                stmt.setString(2,new String(Base64.getDecoder().decode(row[1]),StandardCharsets.UTF_8));
                n+=stmt.executeUpdate();
            }
            return n;
        }
    }
}
