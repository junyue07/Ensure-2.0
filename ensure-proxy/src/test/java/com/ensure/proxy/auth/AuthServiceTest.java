package com.ensure.proxy.auth;

import com.ensure.proxy.config.*;
import com.ensure.contracts.RequestIdentity;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.*;

class AuthServiceTest {
    @TempDir Path temp;

    @Test void saltsAreIndependentAndParametersAreValidated() {
        String secret = UUID.randomUUID().toString();
        var one = PasswordHash.create(secret.toCharArray());
        var two = PasswordHash.create(secret.toCharArray());
        assertNotEquals(one.salt(),two.salt());
        assertTrue(one.iterations() >= 600000);
        assertEquals(16,Base64.getDecoder().decode(one.salt()).length);
        assertEquals(32,Base64.getDecoder().decode(one.derived()).length);
        assertFalse(one.toString().contains(one.derived()));
        assertThrows(IllegalArgumentException.class,() ->
                new PasswordHash(one.algorithm(),1,one.salt(),one.derived()));
    }

    @Test void monotonicExpiryCleanupCloseAndRestart() throws Exception {
        var file = temp.resolve("local.json");
        var now = new AtomicLong();
        String password = UUID.randomUUID().toString();
        var user = new AuthConfig.Account("U","account",PasswordHash.create(password.toCharArray()),true,Set.of("A"));
        new JsonMapper().writeValue(file.toFile(),new AuthConfig.Accounts(List.of(user)));
        var config = new AuthConfig(file.toString(),1800,1,1,Map.of("A",Set.of("education.read")),
                Map.of("/api/info",new AuthConfig.Route(AuthConfig.Kind.STUDENT,com.ensure.contracts.AccessScene.VIEW)),
                Map.of());
        var service = new AuthService(config,now::get);
        String renewed;
        try (service) {
            assertTrue(service.accept("127.0.0.1"));
            assertFalse(service.accept("127.0.0.1"));
            var login = service.login("account",password.toCharArray());
            assertFalse(login.toString().contains(login.accessToken()));
            now.set(SECONDS.toNanos(1800)-1);
            assertTrue(service.authenticate(login.accessToken(),false).authenticated());
            now.incrementAndGet();
            assertNull(service.authenticate(login.accessToken(),false));
            assertTrue(service.accept("127.0.0.1"));
            var other = service.login("account",password.toCharArray());
            now.addAndGet(SECONDS.toNanos(1800));
            service.cleanup();
            assertNull(service.authenticate(other.accessToken(),false));
            renewed = service.login("account",password.toCharArray()).accessToken();
        }
        assertNull(service.authenticate(renewed,false));
        try (var restarted = new AuthService(config,now::get)) {
            assertNull(restarted.authenticate(renewed,false));
        }
    }

    @Test void membershipSupportsSeveralUsersAndProjectsWithoutGivingEveryoneFullAccess() throws Exception {
        var cfg = AuthConfig.file(Path.of("../config/auth.example.json"),AuthConfig.class);
        var projects = Map.of("A", new AuthConfig.Project(false,Set.of("one","two")),
                "B", new AuthConfig.Project(false,Set.of("one")));
        var policy = new AuthConfig(cfg.accountsPath(),1800,3,2,cfg.permissions(),cfg.routes(),projects);
        var data = new JsonMapper().readTree("""
                {"data":[{"projectId":"B"},{"projectId":"A"}]}
                """);
        String route = "/api/research/projects";
        for (String id : List.of("one","two","other")) {
            var user = new RequestIdentity(id,id,Set.of("TEACHER"),cfg.permissions().get("TEACHER"));
            var bound = RecordAuthorization.bind(policy,user,route,data);
            assertEquals(id.equals("one"),bound.resolve("req",route,"/data/0/description").fullAllowed());
            assertEquals(!id.equals("other"),bound.resolve("req",route,"/data/1/description").fullAllowed());
            assertFalse(bound.resolve("req",route,"/data/2/description").canReadRecord());
        }
        var readOnly = new RequestIdentity("one","one",Set.of("STUDENT"),Set.of("education.read"));
        assertFalse(RecordAuthorization.bind(policy,readOnly,route,data)
                .resolve("req",route,"/data/1/description").fullAllowed());
    }

    @Test void optionalAuthenticationHasNoAccountFileDependency() throws Exception {
        assertNull(ProxyConfig.load().auth());
        assertNull(ProxyConfig.load("../config/proxy-masking.example.properties").auth());
        var config = AuthConfig.file(Path.of("../config/auth.example.json"),AuthConfig.class);
        assertThrows(IllegalArgumentException.class,() -> config.validate(ResponsePolicy.OFF));
    }
}
