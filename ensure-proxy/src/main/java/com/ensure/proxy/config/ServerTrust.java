package com.ensure.proxy.config;

import javax.net.ssl.*;
import java.net.Socket;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.*;

/** 委托 JSSE 校验链与目标身份，并要求 SAN 存在，避免旧证书回退到 CN。 */
final class ServerTrust extends X509ExtendedTrustManager {
    private final X509ExtendedTrustManager delegate;
    private final int type;

    ServerTrust(String ca, String host) throws Exception {
        type=io.netty.util.NetUtil.isValidIpV4Address(host) || io.netty.util.NetUtil.isValidIpV6Address(host) ? 7 : 2;
        KeyStore store=null;
        if (!ca.isEmpty()) {
            store=KeyStore.getInstance("PKCS12");
            store.load(null,null);
            try (var in=Files.newInputStream(Path.of(ca))) {
                for (var item:CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                    var cert=(X509Certificate)item;
                    cert.checkValidity();
                    if (cert.getBasicConstraints()<0) throw new CertificateException("需要 CA");
                    store.setCertificateEntry("ca-"+store.size(),cert);
                }
            }
            if (store.size()==0) throw new CertificateException();
        }
        var factory=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        delegate=(X509ExtendedTrustManager)factory.getTrustManagers()[0];
    }

    @Override public void checkServerTrusted(X509Certificate[] chain,String auth,SSLEngine engine)
            throws CertificateException {
        if (!"HTTPS".equals(engine.getSSLParameters().getEndpointIdentificationAlgorithm()))
            throw new CertificateException("需要 HTTPS 身份校验");
        delegate.checkServerTrusted(chain,auth,engine);
        var names=chain[0].getSubjectAlternativeNames();
        if (names==null || names.stream().noneMatch(entry->entry.getFirst().equals(type)))
            throw new CertificateException("缺少目标类型 SAN");
    }

    // 出站仅使用带目标主机的 SSLEngine，禁止无上下文的服务端校验。
    @Override public void checkServerTrusted(X509Certificate[] chain,String auth) throws CertificateException {
        throw new CertificateException("需要 SSLEngine");
    }
    @Override public void checkServerTrusted(X509Certificate[] chain,String auth,Socket socket) throws CertificateException {
        throw new CertificateException("需要 SSLEngine");
    }
    @Override public X509Certificate[] getAcceptedIssuers() { return delegate.getAcceptedIssuers(); }
    @Override public void checkClientTrusted(X509Certificate[] chain,String auth) throws CertificateException {
        delegate.checkClientTrusted(chain,auth);
    }
    @Override public void checkClientTrusted(X509Certificate[] chain,String auth,Socket socket) throws CertificateException {
        delegate.checkClientTrusted(chain,auth,socket);
    }
    @Override public void checkClientTrusted(X509Certificate[] chain,String auth,SSLEngine engine) throws CertificateException {
        delegate.checkClientTrusted(chain,auth,engine);
    }
}
