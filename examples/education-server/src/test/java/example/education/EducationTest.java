package example.education;

import java.nio.file.Path;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class EducationTest {
    @TempDir Path dir;

    @Test void accountInitializationCannotOverwrite() throws Exception {
        var seed = dir.resolve("existing");
        java.nio.file.Files.writeString(seed, "untouched");
        assertThrows(java.nio.file.FileAlreadyExistsException.class,
                () -> Accounts.initialize(seed, name -> UUID.randomUUID().toString()));
        assertEquals("untouched", java.nio.file.Files.readString(seed));
    }

    @Test void internalFeedRequiresLoopbackAndValidCredential() throws Exception {
        var key = dir.resolve("key");
        String secret = UUID.randomUUID().toString()+"1234567";
        java.nio.file.Files.writeString(key,secret);
        assertThrows(IllegalStateException.class, () -> new SchoolApi(null,60,key.toString(),"0.0.0.0"));
        MockMvc web = MockMvcBuilders.standaloneSetup(new SchoolApi(null,60,key.toString(),"127.0.0.1")).build();
        web.perform(get("/api/internal/projects").header("X-Upstream-Key","invalid")).andExpect(status().isForbidden());
        web.perform(get("/api/internal/projects").header("X-Upstream-Key",secret,secret)).andExpect(status().isForbidden());
        web.perform(get("/api/internal/projects").header("X-Upstream-Key",secret)
                .header("Authorization","invalid")).andExpect(status().isForbidden());
        web.perform(get("/api/internal/projects").header("X-Upstream-Key",secret)
                .with(r -> { r.setRemoteAddr("192.0.2.1"); return r; })).andExpect(status().isForbidden());
    }

    @Test void invalidPaginationRejectedBeforeDatabaseAccess() throws Exception {
        var api = new SchoolApi(null,60,"","127.0.0.1");
        var request = new org.springframework.mock.web.MockHttpServletRequest();
        request.getSession().setAttribute("user",new Accounts.User(1,"student01","STUDENT"));
        for (int size : new int[]{-1,0,9,Integer.MAX_VALUE}) {
            var error = assertThrows(SchoolApi.Failure.class, () -> api.notices(request,"",1,size));
            assertEquals(400,error.code);
        }
    }

    @Test void persistentDatabaseAndAccess() throws Exception {
        String password = UUID.randomUUID().toString();
        var seed = dir.resolve("accounts.json");
        Accounts.initialize(seed, name -> password);
        String initial = null;
        for (int boot = 0; boot < 2; boot++) {
            try (var ctx = new SpringApplicationBuilder(EducationServer.class).run(
                    "--server.port=0", "--education.seed=" + seed,
                    "--spring.datasource.url=jdbc:h2:file:" + dir.resolve("school"))) {
                var db = ctx.getBean(JdbcTemplate.class);
                assertEquals(20, db.queryForObject("select count(*) from students", Integer.class));
                assertEquals(12, db.queryForObject("select count(*) from projects", Integer.class));
                assertEquals(5, db.queryForObject("select count(*) from accounts where verifier<>?", Integer.class,password));
                String id = db.queryForObject("select dataset_id from installation",String.class);
                if (initial != null) assertEquals(initial,id);
                initial = id;
                MockMvc web = MockMvcBuilders.webAppContextSetup((WebApplicationContext)ctx).build();
                web.perform(get("/api/students").header("X-Role","admin")).andExpect(status().isUnauthorized());
                web.perform(get("/api/internal/students")).andExpect(status().isForbidden());
                web.perform(post("/api/auth/login").contentType("application/json")
                        .content("{}")).andExpect(status().isUnauthorized());
                var login = web.perform(post("/api/auth/login").contentType("application/json")
                        .content("{\"username\":\"student01\",\"password\":\"" + password + "\"}"))
                        .andExpect(status().isOk()).andReturn();
                var session = (MockHttpSession)login.getRequest().getSession(false);
                web.perform(get("/api/students").session(session)).andExpect(jsonPath("$.data.length()").value(1));
                web.perform(get("/api/students/2").session(session)).andExpect(status().isForbidden());
                web.perform(get("/api/research/projects/P002").session(session)).andExpect(status().isForbidden());
                web.perform(get("/api/students?size=0").session(session)).andExpect(status().isBadRequest());
                web.perform(post("/api/auth/logout").session(session)).andExpect(status().isForbidden());
                web.perform(post("/api/auth/logout").session(session).header("X-CSRF",session.getAttribute("csrf")))
                        .andExpect(status().isOk());
                assertTrue(session.isInvalid());
            }
        }
    }
}
