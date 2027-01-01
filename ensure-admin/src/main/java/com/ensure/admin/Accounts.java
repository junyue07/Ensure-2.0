package com.ensure.admin;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.Pbkdf2PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.*;
import java.util.*;
import static com.ensure.admin.Api.*;

@Service
class Accounts {
    enum Role { SUPER_ADMIN, SECURITY_ADMIN, AUDITOR }
    record Principal(long id,String username,String displayName,Role role,long version) {
        public List<String> permissions() {
            var list=new ArrayList<>(List.of("SITE_READ","CONFIG_READ","AUDIT_READ"));
            if (role!=Role.AUDITOR) list.addAll(List.of("CONFIG_EDIT","CONFIG_PUBLISH","CONFIG_ROLLBACK","LAB_ANALYZE"));
            if (role==Role.SUPER_ADMIN) list.add("ADMIN_MANAGE");
            return List.copyOf(list);
        }
    }
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Pbkdf2PasswordEncoder encoder=new Pbkdf2PasswordEncoder("",16,600000,
            Pbkdf2PasswordEncoder.SecretKeyFactoryAlgorithm.PBKDF2WithHmacSHA256);
    private final String dummy=encoder.encode(id());
    @Value("${ensure.bootstrap}") String bootstrap;
    private final Deque<Long> attempts=new ArrayDeque<>();

    Accounts(JdbcTemplate db,TransactionTemplate tx) { this.db=db; this.tx=tx; }

    @PostConstruct void init() throws Exception {
        if (!bootstrap.isBlank() && db.queryForObject("select count(*) from admin_user",Long.class)==0) {
            var file=Path.of(bootstrap);
            if (Files.size(file)>512) throw new IllegalArgumentException("初始化文件过大");
            create("console","Console",Role.SUPER_ADMIN,Files.readString(file).strip());
            Files.delete(file);
        }
    }

    private String hash(String value) {
        require(value!=null && value.length()>=14 && value.length()<=128 && !value.isBlank(),400,"PASSWORD_POLICY");
        return encoder.encode(value);
    }

    synchronized void create(String username,String name,Role role,String password) {
        require(username!=null && username.matches("[a-zA-Z][a-zA-Z0-9_-]{2,47}") && role!=null
                && name!=null && !name.isBlank() && name.length()<=80,400,"INVALID_ACCOUNT");
        db.update("insert into admin_user(username,display_name,role,password_hash,enabled,created_at,updated_at) values(?,?,?,?,true,?,?)",
                username,name,role.name(),hash(password),now(),now());
    }

    private synchronized void limit() {
        long start=System.nanoTime()-60_000_000_000L;
        while (!attempts.isEmpty() && attempts.peekFirst()<start) attempts.removeFirst();
        require(attempts.size()<20,429,"LOGIN_LIMIT");
        attempts.addLast(System.nanoTime());
    }

    Principal login(String username,String password) {
        limit();
        var rows=db.queryForList("select * from admin_user where username=?",username);
        var row=rows.isEmpty() ? Map.<String,Object>of() : rows.getFirst();
        boolean match=password!=null && password.length()<=128 && encoder.matches(password,(String)row.getOrDefault("password_hash",dummy));
        require(match && Boolean.TRUE.equals(row.get("enabled")),401,"LOGIN_FAILED");
        var user=new Principal((long)row.get("id"),username,(String)row.get("display_name"),
                Role.valueOf((String)row.get("role")),(long)row.get("version"));
        require(db.update("update admin_user set last_login_at=? where id=? and enabled and version=?",
                now(),user.id(),user.version())==1,401,"LOGIN_FAILED");
        return user;
    }

    boolean current(Principal who) {
        return db.queryForObject("select count(*) from admin_user where id=? and enabled and version=?",
                Long.class,who.id(),who.version())==1;
    }

    void password(Principal who,String oldPassword,String next) {
        limit();
        String stored=db.queryForObject("select password_hash from admin_user where id=?",String.class,who.id());
        require(oldPassword!=null && oldPassword.length()<=128 && encoder.matches(oldPassword,stored)
                && !oldPassword.equals(next),400,"PASSWORD_INVALID");
        require(db.update("update admin_user set password_hash=?,updated_at=?,version=version+1 where id=? and enabled and version=?",
                hash(next),now(),who.id(),who.version())==1,409,"CONFLICT");
    }

    /** 单机串行修改管理员，提交前保证仍有可用的超级管理员。 */
    synchronized void change(long id,boolean enabled,Role role,long version) {
        require(role!=null,400,"INVALID_ROLE");
        tx.executeWithoutResult(status->{
            require(db.update("update admin_user set enabled=?,role=?,updated_at=?,version=version+1 where id=? and version=?",
                    enabled,role.name(),now(),id,version)==1,409,"CONFLICT");
            require(db.queryForObject("select count(*) from admin_user where enabled and role='SUPER_ADMIN'",Long.class)>0,
                    409,"LAST_SUPER_ADMIN");
        });
    }
}
