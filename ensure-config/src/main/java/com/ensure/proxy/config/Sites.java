package com.ensure.proxy.config;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

/** 入口表启动时冻结。每个条目只引用自己的单站配置，不在请求中拼接文件名。 */
public record Sites(long version, String bind, int httpPort, int httpsPort, boolean redirect, List<Site> sites) {
    public record Site(String siteId, String name, boolean enabled, List<String> domains, String properties,
                       String keyStore, String passwordFile, String upstreamHostHeader, String upstreamCa,
                       String authorizationCa) {
        public Site {
            if (!siteId.matches("[a-z][a-z0-9-]{0,47}") || name.isBlank() || properties.isBlank()
                    || domains.isEmpty() || domains.size()>32) throw new IllegalArgumentException("站点定义无效");
            domains = domains.stream().map(Sites::domain).toList();
            if (!upstreamHostHeader.isEmpty()) host(upstreamHostHeader);
        }
    }

    public Sites {
        sites = List.copyOf(sites);
        if (version<1 || sites.size()>32 || sites.stream().noneMatch(Site::enabled)
                || bind.isBlank() || httpPort==httpsPort || redirect && (httpsPort==0 || httpPort==0)
                || httpPort!=0 && !redirect && !"127.0.0.1".equals(bind))
            throw new IllegalArgumentException("监听或站点配置无效，明文代理仅限回环地址");
        ProxyConfig.range("httpPort",httpPort,0,65535);
        ProxyConfig.range("httpsPort",httpsPort,0,65535);
        var ids = new HashSet<String>();
        var names = new HashSet<String>();
        for (var site : sites) {
            if (!ids.add(site.siteId()) || site.domains().stream().anyMatch(d -> !names.add(d)))
                throw new IllegalArgumentException("站点 ID 或域名重复");
            if (httpsPort!=0 && site.enabled() && (site.keyStore().isBlank() || site.passwordFile().isBlank()))
                throw new IllegalArgumentException("缺少站点证书");
        }
    }

    public static Sites load(Path path) throws IOException {
        try { return AuthConfig.decode(JsonRuleLoader.read(path), Sites.class); }
        catch (Exception invalid) { throw new IOException("站点清单格式、域名或监听配置错误"); }
    }

    /** 仅精确 ASCII DNS 名，去掉一个根点，拒绝空标签及数字顶级域。 */
    public static String domain(String name) {
        if (name.endsWith(".")) name=name.substring(0,name.length()-1);
        if (name.isEmpty() || name.length()>253 || !name.matches("[a-zA-Z0-9.-]+")
                || name.substring(name.lastIndexOf('.')+1).matches("[0-9]+"))
            throw new IllegalArgumentException("非法域名");
        for (String label:name.split("\\.",-1)) {
            if (label.isEmpty() || label.length()>63 || label.startsWith("-") || label.endsWith("-"))
                throw new IllegalArgumentException("非法域名标签");
        }
        return name.toLowerCase(Locale.ROOT);
    }

    public static String host(String value) {
        int colon=value.indexOf(':');
        if (colon<0) return domain(value);
        String port=value.substring(colon+1);
        if (!port.matches("[0-9]{1,5}")) throw new IllegalArgumentException("非法端口");
        ProxyConfig.range("Host port",Integer.parseInt(port),1,65535);
        return domain(value.substring(0,colon));
    }

    public static String resolve(List<String> hosts, boolean tls, String sni) {
        if (hosts.size()!=1) throw new IllegalArgumentException("需要唯一 Host");
        var name=host(hosts.getFirst());
        if (tls && (sni==null || !domain(sni).equals(name))) throw new IllegalArgumentException("SNI 不匹配");
        return name;
    }

    /** 一个运行实例独占计数，生命周期与对应连接池一致。 */
    public static final class Transport {
        public final Site site;
        public final String scheme;
        public final LongAdder requests=new LongAdder(), forwarded=new LongAdder(), masked=new LongAdder(),
                upstreamErrors=new LongAdder(), tlsErrors=new LongAdder(), fallbacks=new LongAdder();

        Transport(Site site, String scheme) {
            this.site=site;
            this.scheme=scheme;
        }

        public void failure(Throwable failure) {
            for (Throwable error=failure; error!=null; error=error.getCause()) {
                if (error instanceof javax.net.ssl.SSLException) {
                    tlsErrors.increment();
                    break;
                }
            }
        }
    }
}
