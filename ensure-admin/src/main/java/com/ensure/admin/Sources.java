package com.ensure.admin;

import com.ensure.proxy.config.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import static com.ensure.admin.Api.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** 管理路径仅来自启动参数和预先指定的服务端清单。API 只接受站点标识和类型。 */
@Component
class Sources {
    record Site(String id,String name,List<String> domains,boolean enabled,ProxyConfig config,String fingerprint) {
        String mode() { return config.remote()!=null?"REMOTE":config.auth()!=null?"LOCAL":"PASSTHROUGH"; }
        Path target(HotConfig type) {
            var path=type.path(config);
            require(path!=null,404,"CONFIG_NOT_FOUND");
            return path;
        }
    }
    private final Path root;
    private final String files;
    final Path status;

    Sources(@Value("${ensure.root}") String root,@Value("${ensure.sources}") String files,
            @Value("${ensure.status}") String status) {
        this.root=Path.of(root).toAbsolutePath().normalize();
        this.files=files;
        this.status=Path.of(status);
    }

    Path allowed(Path file) throws IOException {
        var path=file.toAbsolutePath().normalize();
        require(path.startsWith(root) && path.toRealPath().startsWith(root.toRealPath())
                && Files.isRegularFile(path) && !Files.isSymbolicLink(path),400,"SOURCE_DENIED");
        return path;
    }

    Map<String,Site> read() {
        var result=new LinkedHashMap<String,Site>();
        if (files.isBlank()) return result;
        var targets=new HashSet<Path>();
        var domains=new HashSet<String>();
        try {
            for (var file:files.split(",")) {
                var path=allowed(Path.of(file.strip()));
                if (file.endsWith(".json")) {
                    var manifest=Sites.load(path);
                    for (var site:manifest.sites()) {
                        for (var d:site.domains()) require(domains.add(d),409,"DOMAIN_CONFLICT");
                        add(result,targets,allowed(Path.of(site.properties())),site);
                    }
                } else add(result,targets,path,null);
            }
            return result;
        } catch (Problem e) { throw e; }
        catch (Exception invalid) { throw new Problem(422,"INVALID_SOURCE"); }
    }

    private void add(Map<String,Site> sites,Set<Path> targets,Path properties,Sites.Site site) throws IOException {
        var props=new Properties();
        var bytes=HotConfig.read(properties);
        props.load(new StringReader(new String(bytes,UTF_8)));
        for (var key:List.of("upstream.credential-file","auth.path","auth.remote-path","ai.path","rules.path","masking.path"))
            if (props.containsKey(key)) allowed(Path.of(props.getProperty(key).strip()));
        var config=ProxyConfig.loadSite(site,properties.toString());
        String id=config.siteId();
        require(!sites.containsKey(id),409,"SITE_CONFLICT");
        for (var type:HotConfig.values()) {
            var file=type.path(config);
            if (file!=null) require(targets.add(allowed(file).toRealPath()),409,"SHARED_TARGET");
        }
        var fingerprint=HotConfig.hash((HotConfig.pathHash(properties)+HotConfig.hash(bytes)+site).getBytes(UTF_8));
        sites.put(id,new Site(id,site==null?"单站点":site.name(),site==null?List.of():site.domains(),
                site==null || site.enabled(),config,fingerprint));
    }

    HotConfig.Receipt receipt(Site site,HotConfig type) {
        try {
            var receipt=HotConfig.receiptAt(type.receipt(status,site.id()));
            if (site.id().equals(receipt.siteId()) && type==receipt.configType()
                    && HotConfig.pathHash(site.target(type)).equals(receipt.pathHash())) return receipt;
        } catch (Exception unavailable) { /* 无法验证的状态不能代表已生效。 */ }
        return null;
    }
}
