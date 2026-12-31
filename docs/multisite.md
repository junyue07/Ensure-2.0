# 12C 多站点运行与隔离

## 本机演示

在仓库根目录使用 Windows、PowerShell 7.2+、JDK 21、Maven、Python 3 标准库、已有 models 和 DJL 原生缓存。旧 education-demo 与这里共用 19093，请先停止旧演示。无参数运行会按顺序构建、初始化、启动、检查站点、展示对照，并保留三个进程。也可分开执行。

```powershell
.\scripts\multisite-demo.ps1 Build
.\scripts\multisite-demo.ps1 Init
.\scripts\multisite-demo.ps1 Start
.\scripts\multisite-demo.ps1 Sites
.\scripts\multisite-demo.ps1 Compare
.\scripts\multisite-demo.ps1 Stop
.\scripts\multisite-demo.ps1 Verify
.\scripts\multisite-demo.ps1 Benchmark
```

Build 复用原有构建脚本，支持 -Jdk、-Repository。运行支持 -DjlCache。Init 初始化独立证书、凭据和文件库。Verify 和 Benchmark 独占演示端口，会停止脚本已登记的演示进程，按场景重新生成本地运行配置，结束后恢复标准配置并关闭进程。请将自定义配置保存在演示目录之外。脚本基于进程创建时间、PID 和随机停止文件管理本次启动的 JVM。端口冲突直接报错，不终止陌生进程。Sites 比较经代理和直连获得的数据库标识。

## 站点配置

[清单模板](../config/sites.example.json)引用 Init 生成的各站文件。所有相对路径以代理启动目录为基准。清单采用严格 JSON，包含版本、监听地址、HTTP 和 HTTPS 端口、跳转开关及站点列表。端口 0 表示关闭该入口。仅回环监听可开启明文代理。只保留一项启用站点即可运行单站 HTTPS。

- 每站填写唯一 siteId、名称、enabled、精确 domains、properties 及 [TLS 文件](tls.md)。最多 32 个站点，每站最多 32 个域名。域名按 ASCII 大小写折叠并移除一个末尾根点。不使用泛域名、IP 字面量入口或转发头路由。Host 可带 1 到 65535 的端口。缺失、重复、非法 Host 或 SNI 不符拒绝处理。未知 HTTP 站点返回 421。
- properties 复用原有字段，proxy.host、proxy.port 保留作兼容校验，实际入口以清单为准。upstream.scheme、host、port 固定回源。upstreamHostHeader 为空时使用源站主机和端口，非空时使用配置的 DNS 名和可选端口。地址不得指向网关自身。连接、读超时、容量和审计队列沿用原配置。
- 认证使用 PASSTHROUGH、LOCAL 搭配 auth.path 或 REMOTE 搭配 auth.remote-path。参考[接入说明](education-integration.md)及[远程契约](remote-authorization.md)。REMOTE 授权路径保持与业务同源。使用客户独立的、仅绑定当前站点域名的 Secure、HttpOnly 会话 Cookie。接入方须确保会话签发与验证独立，避免跨站共享父域 Cookie、会话存储或签名凭据。
- rules.path 管理请求规则、滑动窗口和封禁。response.routes 指定响应保护范围，masking.path 管理脱敏与识别来源。每站使用不同的规则、脱敏、账户文件和服务凭据。热更新由 rules.reload-enabled 和 rules.reload-interval-ms 控制。只有独立文件内版本递增且校验通过才发布。两文件独立更新，未提供跨文件事务。请求进入过滤链之前固定当时的两份快照。站点清单、路由范围、域名、监听、认证、证书、信任源和模型配置变更需重启。
- 不设置 ai.path 时默认关闭模型。开启后，相同真实模型目录、ORT 线程和批量容量配置共享一个后端，进程运行期间不得原地替换模型文件。不同模型或不兼容配置拒绝启动。每站独占有界工作队列、超时器和线程，AI 工作线程合计上限 8。一个站点无法填满另一站队列，CPU、堆和事件循环仍有竞争。站点停止接收后排空请求，最后一个 AI 工作线程退出再释放共享后端。
- MultiSiteServer.stats(siteId) 提供请求、转发、修改字段、上游及 TLS 错误、响应失败、WAF、授权、AI 与审计计数。forwarded 表示已收到完整上游响应，包含业务错误码。AI 回退和远程授权失败分别查看子统计，不直接相加。无法归属的 SNI 拒绝单独统计。站点审计通过独立有界队列输出，队列满计入丢弃。访问、授权与安全事件通过 siteId 和 requestId 关联。无管理 HTTP 接口。

## 独立运行正式 JAR

以下命令使用已准备好的本地文件。手工运行时不用脚本的 PID 管理，在每个终端用 Ctrl+C 结束。两个客户分别在自己的工作目录读取 application.properties、local/accounts.json、local/service.key 和 H2 库。每站一个 PowerShell 窗口，均从仓库根目录执行下列命令，第二个窗口将 education 换为 research。

```powershell
$site='education'
$jar=(Resolve-Path examples/education-server/target/education-server.jar).Path
Push-Location "config/local/multisite/$site"
try {
    $env:CUSTOMER_STORE_PASSWORD=(Get-Content customer.pass -Raw).Trim()
    java -jar $jar
} finally {
    Remove-Item Env:CUSTOMER_STORE_PASSWORD
    Pop-Location
}
```

代理窗口在仓库根目录执行。只需部署代理 JAR、清单和引用文件，启用 AI 时还需同版本部署模型及原生缓存。实际客户接入不使用演示库、测试 CA 或演示控制。

```powershell
$env:DJL_OFFLINE='true'
$env:RUST_FLAVOR='cpu'
$env:DJL_CACHE_DIR=(Resolve-Path ml/runs/onnx-11c/djl).Path
java -jar ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar --sites config/local/multisite/sites.json
```

## 验收与计量

两个独立客户经 18443 访问相同 /api/research/projects。教务站 jw.example.test 对应 127.0.0.1:19093，科研站 research.example.test 对应 127.0.0.1:19094。回环 18084 默认跳转 HTTPS。两个站点的 student01 都通过客户登录，teacher01 分别为 TEACHER 和 MEMBER。教务库 P001 已确认公开、P002 有成员关系，科研库对应记录均无此条件。改变教务库 P002 成员关系后，同一会话立即从明文转为替换，恢复后重新显示，科研站响应保持一致。按客户查询计数检查一次四记录请求只触发一批授权。相同合成标记在教务站阻断，在科研站告警并转发。

[分组结果](multisite-performance.csv)取本机独立进程实测。A 单站 HTTP、B 单站 HTTPS、C 双站 HTTPS 均使用空检测规则和客户管理员的原有只读列表。D 启用双站请求检测，E 和 F 使用 student01 的远程授权目录，分别为 STRICT 规则隐藏和 HYBRID 实体脱敏。A 到 B 同时改变了入站和回源协议。两客户 JVM 在每组都运行，单站组只访问教务。每组新建 12 次连接计量 TCP 或 TCP 加 TLS，客户端信任上下文预先创建。每个线程分别预热并复用各站连接，交替访问，24 次计量，逐条检查返回内容。耗时单位为毫秒，auth 和 ai 分别取授权与模型计算日志，空白表示不适用。工作集通过 Windows GetProcessMemoryInfo 在各组结束时读取，合计为三个 JVM 的工作集之和，可能重复计算共享页。loads 为实际初始化的模型组合数。one 和 mixed 分别补测单 AI 站点和一 AI 一规则站点。短时测试的 P99 近似本组最大值，不代表持续容量。

### 四条记录、并发 4 的结果

| 组别 | P50 | P95 | P99 | 有效请求/秒 | 授权 P50 | AI P50 | WAF MiB | 合计 MiB | 模型加载 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| A | 9.85 | 12.41 | 13.47 | 393.79 | — | — | 210.7 | 607.1 | 0 |
| B | 10.85 | 17.11 | 18.25 | 342.75 | — | — | 312.0 | 718.4 | 0 |
| C | 13.09 | 15.99 | 18.62 | 304.0 | — | — | 320.9 | 739.4 | 0 |
| D | 12.13 | 15.14 | 15.27 | 325.18 | — | — | 328.6 | 750.7 | 0 |
| E | 13.32 | 23.28 | 23.92 | 281.53 | 4.84 | — | 353.3 | 768.9 | 0 |
| F | 237.39 | 263.44 | 266.32 | 16.49 | 2.98 | 229.53 | 1854.0 | 2253.1 | 1 |
| one | 249.37 | 266.35 | 266.44 | 15.79 | 3.85 | 236.07 | 1832.8 | 2229.6 | 1 |
| mixed | 28.31 | 261.31 | 267.13 | 30.56 | 3.51 | 234.53 | 1830.1 | 2229.5 | 1 |

26 组共 624 次计量，全部符合预热后核验的正文，零保护回退及错误。A 和 B 的新连接 P50 分别为 0.55 和 26.99 ms，后者包含 TCP 与证书验证。四记录并发 4 的长连接 P50 分别为 9.85 和 10.85 ms。双 AI 站点工作集比单 AI 站点本次读数多 21.2 MiB，两者各初始化一次 NER 与分类模型组合。未测试重复加载模型的对照，不能从工作集差值推导节省比例。

测试使用 JDK 21、ONNX Runtime CPU 1.17.3，分站各 4 个工作线程、16 项队列、批量上限 8、算子内线程 2、算子间线程 1 和原有 1000 ms 推理时限。仅 Verify 的超时故障场景单独缩短教务站时限。未测试公网、长期高负载或多实例故障切换。
