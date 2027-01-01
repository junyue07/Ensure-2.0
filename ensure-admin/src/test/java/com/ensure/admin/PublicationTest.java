package com.ensure.admin;

import com.ensure.proxy.config.HotConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.*;
import java.util.*;
import static com.ensure.proxy.config.HotConfig.SECURITY_RULES;
import static org.junit.jupiter.api.Assertions.*;

class PublicationTest {
    @TempDir Path temp;
    JdbcTemplate db;
    Catalog catalog;
    Publications service;
    TransactionTemplate tx;
    Sources sources;
    Path rules;
    byte[] original;
    String originalId;

    @BeforeEach void init() throws Exception {
        var ds=new DriverManagerDataSource("jdbc:h2:mem:"+Api.id()+";DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        var schema=new ResourceDatabasePopulator(new ClassPathResource("schema.sql"));
        schema.execute(ds);
        schema.execute(ds);
        db=new JdbcTemplate(ds);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        rules=Files.copy(Path.of("../config/rules.json"),temp.resolve("rules.json"));
        original=Files.readAllBytes(rules);
        var file=Files.writeString(temp.resolve("proxy.properties"),Files.readString(Path.of("../config/proxy-education.example.properties"))
                .replace("config/rules-security.example.json",rules.toString().replace('\\','/')));
        sources=new Sources(temp.toString(),file.toString(),temp.resolve("status").toString());
        catalog=new Catalog(sources,db,new ObjectMapper());
        service=new Publications(catalog,db,sources,tx);
        assertEquals(1,catalog.importAll("editor"));
        originalId=(String)catalog.head("single",SECURITY_RULES).get("revision_id");
    }

    @Test void snapshotSequenceAndInstances() {
        var dash=new Dashboard(db,sources);
        var instance=UUID.randomUUID();
        var old=new com.ensure.proxy.config.Minute("single",instance,60000,1,61000,62000,2,1,0,0,0,1,2,0,0,0);
        var next=new com.ensure.proxy.config.Minute("single",instance,60000,2,61000,65000,4,1,1,0,0,1,2,0,0,0);
        dash.merge(old);
        dash.merge(next);
        dash.merge(next);
        dash.merge(old);
        dash.merge(new com.ensure.proxy.config.Minute("single",UUID.randomUUID(),60000,1,66000,67000,1,0,0,0,0,1,0,1,0,0));
        var report=dash.report("15m",null,68000);
        assertEquals(5,report.summary().requests());
        assertEquals(2,report.summary().masked());
        assertEquals(2,report.summary().partial());
        assertTrue(report.trend().getLast().partial());
        assertEquals("STALE",dash.report("1h","single",90000).sites().getFirst().state());
    }

    @Test void missingZeroAndInvalidRange() {
        var dash=new Dashboard(db,sources);
        assertNull(dash.report("15m",null,90000).summary());
        dash.merge(new com.ensure.proxy.config.Minute("single",UUID.randomUUID(),60000,1,60000,90000,0,0,0,0,0,0,0,0,0,0));
        var report=dash.report("24h",null,90000);
        assertEquals(1440,report.trend().size());
        assertNull(report.trend().getFirst().counts());
        assertEquals(0,report.trend().getLast().counts().requests());
        assertThrows(Api.Problem.class,()->dash.report("2h",null,90000));
        assertThrows(Api.Problem.class,()->dash.report("1h","unknown",90000));
    }

    @AfterEach void close() { db.execute("shutdown"); }

    private String draft() {
        String id=(String)catalog.create("single",SECURITY_RULES,"editor").get("draft_id");
        String data=((String)catalog.draft(id).get("content")).replace("ALERT","BLOCK");
        catalog.edit(id,1,data,"editor",false);
        catalog.edit(id,2,data,"editor",true);
        return id;
    }

    private Map<String,Object> publish() { return service.publish(draft(),3,"test","editor",false); }

    private void ack(Map<String,Object> record,boolean accepted,long age,String hash) throws Exception {
        var proc=ProcessHandle.current();
        var stamp=Api.now()-age;
        var receipt=new HotConfig.Receipt("single",SECURITY_RULES,Api.id(),proc.pid(),
                proc.info().startInstant().orElseThrow().toEpochMilli(),HotConfig.pathHash(rules),
                accepted?2:1,accepted?hash:HotConfig.hash(original),2,hash,accepted?"APPLIED":"REJECTED",
                stamp,stamp,accepted?"":"INVALID_CONFIG");
        HotConfig.write(SECURITY_RULES.receipt(sources.status,"single"),receipt);
        service.reconcile();
    }

    @Test void importAndEditAreReadOnly() throws Exception {
        assertEquals(0,catalog.importAll("editor"));
        String id=draft();
        assertThrows(Api.Problem.class,()->catalog.edit(id,1,"{}","other",false));
        assertArrayEquals(original,Files.readAllBytes(rules));
        assertEquals(1,db.queryForObject("select count(*) from config_revision",Integer.class));
        assertThrows(Api.Problem.class,()->sources.allowed(Path.of("../config/rules.json")));
    }

    @Test void staleOrMismatchedReceiptsCannotConfirm() throws Exception {
        var row=publish();
        var pid=(String)row.get("publish_id");
        ack(row,true,10000,(String)row.get("sha256"));
        assertEquals("WRITTEN",service.get(pid).get("status"));
        ack(row,true,0,HotConfig.hash(original));
        assertEquals("WRITTEN",service.get(pid).get("status"));
        ack(row,true,0,(String)row.get("sha256"));
        assertEquals("APPLIED",service.get(pid).get("status"));
        var revert=service.publish(originalId,2,"restore","admin",true);
        assertEquals(3L,revert.get("target_version"));
        assertEquals(HotConfig.object(original).put("version",3),HotConfig.object(Files.readAllBytes(rules)));
        assertArrayEquals(original,Catalog.content(catalog.revision(originalId)));
    }

    @Test void staleDraftAndDuplicateCannotOverwrite() throws Exception {
        String stale=draft(),current=draft();
        var row=service.publish(current,3,"test","editor",false);
        ack(row,true,0,(String)row.get("sha256"));
        assertThrows(Api.Problem.class,()->service.publish(stale,3,"again","editor",false));
        assertThrows(Api.Problem.class,()->service.publish(current,3,"again","editor",false));
        assertEquals(row.get("sha256"),HotConfig.hash(Files.readAllBytes(rules)));
    }

    @Test void atomicFailureLeavesOldBytes() throws Exception {
        Files.createDirectory(temp.resolve("rules.json.previous"));
        assertEquals("FAILED",publish().get("status"));
        assertArrayEquals(original,Files.readAllBytes(rules));
        assertEquals(1L,catalog.head("single",SECURITY_RULES).get("version"));
    }

    @Test void externalMutationBlocksWrite() throws Exception {
        var id=draft();
        Files.writeString(rules,"{}");
        assertThrows(Api.Problem.class,()->service.publish(id,3,"test","editor",false));
        assertEquals("{}",Files.readString(rules));
    }

    @Test void proxyRejectionRestoresExactPreviousBytes() throws Exception {
        var row=publish();
        ack(row,false,0,(String)row.get("sha256"));
        assertEquals("REJECTED",service.get((String)row.get("publish_id")).get("status"));
        assertArrayEquals(original,Files.readAllBytes(rules));
        assertEquals(1L,catalog.head("single",SECURITY_RULES).get("version"));
    }

    @Test void recoverAfterRenameBeforeDatabaseUpdate() throws Exception {
        var row=publish();
        db.update("update publish_record set status='PENDING'");
        db.update("update config_head set revision_id=?",originalId);
        new Publications(catalog,db,sources,tx).reconcile();
        assertEquals("WRITTEN",service.get((String)row.get("publish_id")).get("status"));
        assertEquals(2L,catalog.head("single",SECURITY_RULES).get("version"));
    }

    @Test void recoverBeforeRenameDoesNotReplay() throws Exception {
        var row=publish();
        db.update("update publish_record set status='PENDING'");
        db.update("update config_head set revision_id=?",originalId);
        Files.write(rules,original);
        service.reconcile();
        assertEquals("FAILED",service.get((String)row.get("publish_id")).get("status"));
        assertArrayEquals(original,Files.readAllBytes(rules));
    }

    @Test void dbFailureRollsBackIntentBeforeWriting() throws Exception {
        var id=draft();
        db.execute("alter table publish_record add constraint fixture check(operation='ROLLBACK')");
        assertThrows(org.springframework.dao.DataAccessException.class,
                ()->service.publish(id,3,"test","editor",false));
        assertArrayEquals(original,Files.readAllBytes(rules));
        assertEquals(3L,catalog.draft(id).get("version"));
        assertEquals(1,db.queryForObject("select count(*) from config_revision",Integer.class));
    }
}
