package com.ensure.admin;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import java.nio.file.*;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;

class AuditStoreTest {
    @Test void readingSitesAloneDoesNotGrantAuditAccess() {
        var reader=org.springframework.security.authentication.UsernamePasswordAuthenticationToken.authenticated(
                "reader",null,org.springframework.security.core.authority.AuthorityUtils.createAuthorityList("SITE_READ"));
        assertFalse(Security.AUDIT.authorize(()->reader,null).isGranted());
    }

    @Test void sealedSegmentsDeduplicateAndSurviveBadLinesAndRestart(@TempDir Path dir) throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:audit;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
        var db=new JdbcTemplate(ds);
        var tx=new DataSourceTransactionManager(ds);
        var store=new AuditStore(db,null,tx);
        long now=System.currentTimeMillis()-30000;
        String prefix=now+"-"+UUID.randomUUID()+"-";
        String row="""
                {"site":"demo","instance":"%s","id":"%s","ended":%d,"hits":[],"details":[],
                 "method":"GET","disposition":"BLOCK","causes":[],"types":[],"actions":[]}
                """.formatted(prefix.substring(14,50),UUID.randomUUID(),now).replace("\n","")+"\n";
        Files.writeString(dir.resolve(prefix+"1.tmp"),row);
        assertEquals(0,store.sync("demo",dir).recovered());
        Files.writeString(dir.resolve(prefix+"2.jsonl"),"bad\n"+row+row+"{");
        var first=store.sync("demo",dir);
        assertEquals(1,first.recovered());
        assertEquals(1,first.gaps());
        assertEquals(2,first.invalid());
        Files.writeString(dir.resolve(prefix+"1.jsonl"),row);
        assertEquals(0,new AuditStore(db,null,tx).sync("demo",dir).gaps());
        assertEquals(1,db.queryForObject("select count(*) from audit_request",Integer.class));
        assertEquals(2,db.queryForObject("select count(*) from audit_segment",Integer.class));
    }
}
