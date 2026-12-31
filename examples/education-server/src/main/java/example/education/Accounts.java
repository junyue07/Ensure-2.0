package example.education;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.function.Function;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import org.springframework.jdbc.core.JdbcTemplate;

final class Accounts {
    private static final List<String> USERS = List.of("student01","teacher01","member01","member02","admin01");
    private static final List<String> ROLES = List.of("STUDENT","TEACHER","MEMBER","MEMBER","ADMIN");
    record User(int id, String username, String role, @com.fasterxml.jackson.annotation.JsonIgnore long revision) {
        User(int id,String username,String role) { this(id,username,role,0); }
        boolean admin() { return role.equals("ADMIN"); }
    }

    private static byte[] derive(String password, byte[] salt) {
        var spec = new PBEKeySpec(password.toCharArray(), salt, 600000, 256);
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException ex) {
            throw new IllegalStateException("无法初始化口令校验");
        } finally {
            spec.clearPassword();
        }
    }

    static void initialize(Path seed, Function<String,String> passwords) throws IOException {
        var out = new ObjectMapper().createObjectNode();
        var random = new SecureRandom();
        for (String name : USERS) {
            byte[] salt = new byte[16];
            random.nextBytes(salt);
            out.putObject(name).put("salt", salt).put("verifier", derive(passwords.apply(name),salt));
        }
        Files.write(seed, new ObjectMapper().writeValueAsBytes(out), StandardOpenOption.CREATE_NEW);
    }

    static void insert(JdbcTemplate db, Path seed) throws IOException {
        var entries = new ObjectMapper().readTree(Files.readAllBytes(seed));
        for (int i = 0; i < USERS.size(); i++) {
            var item = entries.path(USERS.get(i));
            var salt = item.required("salt");
            var hash = item.required("verifier");
            if (salt.binaryValue().length != 16 || hash.binaryValue().length != 32)
                throw new IOException("账户格式错误");
            db.update("insert into accounts(id,username,salt,verifier,user_role,enabled) values(?,?,?,?,?,true)", i+1, USERS.get(i),
                    salt.asText(), hash.asText(), ROLES.get(i));
        }
    }

    // 未知用户也执行同样的派生运算，不返回可区分的失败原因。
    static User authenticate(JdbcTemplate db, String name, String password) {
        var rows = db.queryForList("select * from accounts where username=?", name);
        if (rows.isEmpty()) {
            derive(password, new byte[16]);
            return null;
        }
        var row = rows.getFirst();
        var decode = Base64.getDecoder();
        byte[] actual = derive(password, decode.decode((String)row.get("salt")));
        if (!MessageDigest.isEqual(actual, decode.decode((String)row.get("verifier")))
                || !Boolean.TRUE.equals(row.get("enabled"))) return null;
        return new User((int)row.get("id"),name,(String)row.get("user_role"),(long)row.get("revision"));
    }
}
