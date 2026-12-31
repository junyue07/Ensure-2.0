package com.ensure.proxy.config;

import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslProvider;
import reactor.netty.http.client.HttpClient;

import javax.net.ssl.KeyManagerFactory;
import java.nio.file.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.util.*;

public final class SiteTls {
    private SiteTls() {}

    /** 两种出站连接采用相同验证要求，但使用各自的信任源和独立连接池。 */
    public static HttpClient secure(HttpClient client, ProxyConfig config, boolean authorization) {
        var t=config.transport();
        if (t==null || !"https".equals(t.scheme)) return client;
        String ca=authorization ? t.site.authorizationCa() : t.site.upstreamCa();
        try {
            var builder=SslContextBuilder.forClient().sslProvider(SslProvider.JDK).protocols("TLSv1.3","TLSv1.2");
            builder.trustManager(new ServerTrust(ca,config.upstreamHost()));
            var context=builder.build();
            return client.secure(spec -> spec.sslContext(context).handshakeTimeoutMillis(5000)
                    .handlerConfigurator(handler -> {
                        // 校验 URI 中的实际主机名或 IP，不能由可配置的 HTTP Host 代替。
                        var engine=handler.engine();
                        var params=engine.getSSLParameters();
                        params.setEndpointIdentificationAlgorithm("HTTPS");
                        engine.setSSLParameters(params);
                    }));
        } catch (Exception invalid) {
            throw new IllegalArgumentException("站点出站 TLS 信任配置错误");
        }
    }

    public static SslContext server(Sites.Site site) {
        char[] password=null;
        try (var in=Files.newInputStream(Path.of(site.keyStore()))) {
            password=Files.readString(Path.of(site.passwordFile())).strip().toCharArray();
            if (password.length==0) throw new KeyStoreException();
            var store=KeyStore.getInstance("PKCS12");
            store.load(in,password);
            var keys=new ArrayList<String>();
            for (var alias:Collections.list(store.aliases())) if (store.isKeyEntry(alias)) keys.add(alias);
            if (keys.size()!=1) throw new KeyStoreException();
            var alias=keys.getFirst();
            var key=(PrivateKey)store.getKey(alias,password);
            var cert=(X509Certificate)store.getCertificate(alias);
            for (var c:store.getCertificateChain(alias)) ((X509Certificate)c).checkValidity();
            var eku=cert.getExtendedKeyUsage();
            if (cert.getBasicConstraints()>=0 || eku!=null && !eku.contains("1.3.6.1.5.5.7.3.1"))
                throw new KeyStoreException();
            var names=new HashSet<String>();
            for (var san:cert.getSubjectAlternativeNames())
                if (san.getFirst().equals(2)) names.add(Sites.domain((String)san.get(1)));
            if (!names.containsAll(site.domains())) throw new KeyStoreException();

            // 通过 JCA 的本地签名自检确认密钥对匹配，启动后只使用 JSSE 完成握手。
            var verifier=Signature.getInstance(switch(key.getAlgorithm()) {
                case "RSA" -> "SHA256withRSA";
                case "EC" -> "SHA256withECDSA";
                default -> throw new KeyStoreException();
            });
            var challenge=new SecureRandom().generateSeed(32);
            verifier.initSign(key);
            verifier.update(challenge);
            var signature=verifier.sign();
            verifier.initVerify(cert);
            verifier.update(challenge);
            if (!verifier.verify(signature)) throw new KeyStoreException();
            var factory=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            factory.init(store,password);
            return SslContextBuilder.forServer(factory).sslProvider(SslProvider.JDK)
                    .protocols("TLSv1.3","TLSv1.2").build();
        } catch (Exception invalid) {
            throw new IllegalArgumentException("站点 "+site.siteId()+" 的 PKCS12、口令、密钥、有效期或 SAN 无效");
        } finally {
            if (password!=null) Arrays.fill(password,'\0');
        }
    }
}
