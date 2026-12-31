package com.ensure.proxy;

import com.ensure.proxy.config.ProxyConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class UpstreamKeyTest {
    @TempDir Path dir;

    private ProxyConfig load(String example, String origin, String secret) throws Exception {
        Path key = dir.resolve("service");
        Files.writeString(key,origin+"\n"+secret);
        Path settings = dir.resolve("proxy.properties");
        String text = Files.readString(Path.of("../config",example))
                .replace("=config/","=../config/").replaceAll("(?m)^upstream.credential-file=.*","")
                .replaceAll("(?m)^ai.path=.*","");
        Files.writeString(settings,text+"\nupstream.credential-file="+key.toString().replace('\\','/'));
        return ProxyConfig.load(settings.toString());
    }

    @Test void credentialMustMatchOrigin() {
        assertThrows(IllegalArgumentException.class,()->load("proxy-education-ai.example.properties",
                "http://127.0.0.1:19094","a".repeat(43)));
    }

    @Test void noAnonymousInjection() {
        assertThrows(IllegalArgumentException.class,()->load("proxy-education.example.properties",
                "http://127.0.0.1:19093","a".repeat(43)));
    }

    @Test void secretNeverPrinted() throws Exception {
        String key = UUID.randomUUID().toString()+"abcdefg";
        var config = load("proxy-education-ai.example.properties","http://127.0.0.1:19093",key);
        assertFalse(config.toString().contains(key));
        assertThrows(IllegalArgumentException.class,()->load("proxy-education-ai.example.properties",config.origin(),"short"));
    }
}
