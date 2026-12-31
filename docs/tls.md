# TLS 配置与验收

## 入站

[站点清单](../config/sites.example.json)为每站指定 keyStore 和 passwordFile。仅支持包含一把 RSA 或 EC 私钥及其证书链的 PKCS12，私钥与容器使用同一非空口令。口令文件按 UTF-8 读取并去掉两端空白。由部署账户提供独立的访问控制。启动时校验有效期、密钥配对、叶证书用途和所有配置域名的 DNS SAN，域名需要精确列入证书。客户端仍需验证签发链。

入口使用 JDK TLS 1.3 / 1.2 和 HTTP/1.1，握手预算 5 秒。按 ClientHello 中的 SNI 查找证书。无 SNI 或 SNI 未登记时拒绝握手。每次 HTTP 请求重新校验唯一 Host，即使同属一个站点的两个别名也不能混用。启用 redirect 时，明文入口只将合法请求 308 到该站第一个域名和已配置的 HTTPS 端口。客户端应直接使用 HTTPS，重定向无法保护第一次明文发送的凭据。

## 出站

- properties 的 upstream.scheme 为 https 时，业务连接使用 upstreamCa，授权连接使用 authorizationCa。空字符串表示使用 JVM 默认信任库。非空时仅读取该文件中的 X.509 CA 证书，可含多张 PEM 证书。
- 通过 JSSE 的 HTTPS 端点识别和默认信任管理器校验链，额外要求 DNS 或 IP 对应类型的 SAN。目标来自 upstream.host，域名用 DNS SAN，IP 用 IP SAN。upstreamHostHeader 只影响 HTTP 头，不充当证书校验目标。示例连接 127.0.0.1，证书含该 IP，业务 Host 配置为 localhost 加端口。
- 授权服务沿用精确同源约束，凭据文件第一行是包含协议和端口的固定 origin，第二行是独立的随机服务凭据。两个客户端均禁止跟随重定向、失败重试及 HTTP 降级。握手最长 5 秒，并受各自的总时限约束。
- 多站点明文回源只允许 127.0.0.1。保留旧的单站点 HTTP 入口用于本地兼容验证。不要将旧入口或演示控制暴露在公网。

## 本机证书

在仓库根目录运行 `.\scripts\multisite-demo.ps1 Init`。脚本通过 JDK keytool 创建两个独立测试 CA、两张站点证书和两张客户证书，叶证书有效期 180 天。使用随机口令，keytool 从子进程环境读取口令。客户测试账户口令用 Windows DPAPI 存储，服务凭据、证书和口令文件位于仅限当前账户的 config/local/multisite 目录。初始化复用已有材料，不自动覆盖或续期。该目录包含本机测试 CA 私钥，禁止复制到正式环境。

启动后可在 PowerShell 7 中执行下列命令。自带脚本使用仅连接回环地址的 Python TLS 客户端，逐站显式指定 CA 和 SNI。以下命令适用于支持指定 CA 文件的 curl 构建。

```powershell
curl.exe --resolve jw.example.test:18443:127.0.0.1 --cacert config/local/multisite/education/ca.pem https://jw.example.test:18443/health
curl.exe --resolve research.example.test:18443:127.0.0.1 --cacert config/local/multisite/research/ca.pem https://research.example.test:18443/health
```

Verify 校验证书身份、TLS 1.2 和默认握手、错误 CA、错误名称、缺失密钥库、错误口令、未知站点、同一连接切换 Host、上游及授权服务证书故障。失败配置只写入本地演示目录，结束后恢复标准清单。无需改动 hosts、Windows 根证书或 Java cacerts。正式部署应单独管理信任来源、密钥访问权限、证书轮换与到期监控。
