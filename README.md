# Ensure-WAF 2.0

本科毕业设计《基于命名实体识别与上下文语义分析的教育科研敏感数据识别及动态脱敏系统设计与实现》。

目标是面向教育科研场景的轻量级应用层安全防护网关。旧方案的代理、业务模型和外部服务耦合，难以单独验证一次响应如何被处理。新版从独立工程开始，先固定模块边界，再逐步加入代理、识别和脱敏。资源节省和模型效果有待实验验证。

## 阶段 13C

[羽戍 Ensure 控制台](docs/console.md)支持按站点编辑、发布和回滚脱敏策略。AI 识别实验仅用于虚构输入，默认关闭。在已构建、初始化的本机演示环境中使用 `StartLab` 显式启用，浏览器只访问管理端。

## 阶段 13B

[Ensure Console 使用与对账](docs/console.md) · [统计接口](docs/admin-api.md)

在已有 13A 本机演示环境中，停止旧服务后运行 `.\scripts\admin-demo.ps1 BuildUI`、`.\scripts\admin-demo.ps1 Start`，首次使用运行 `.\scripts\admin-demo.ps1 SetupUser` 创建独立账号。访问 [本机管理端](http://127.0.0.1:18090/)。需要新版代理才能采集统计，首次构建先执行 Build 和 Init。首页只展示真实采集数据。

## 阶段 13A

[Ensure Console 操作](docs/admin.md) · [管理 API](docs/admin-api.md) · [配置发布与恢复](docs/config-publication.md)

在下方 12C 环境中停止原演示后，用 PowerShell 7.2+ 执行 `.\scripts\admin-demo.ps1`。它构建并启动独立管理端、代理和两个客户进程，演示规则及脱敏策略的真实发布与回滚。运行数据保存在本地 `runtime/console-demo`。执行 `.\scripts\admin-demo.ps1 Stop` 关闭。管理端默认仅监听 127.0.0.1:18090，业务请求无需调用管理端。

## 阶段 12C

[多站点操作与实测](docs/multisite.md) · [TLS 证书与信任配置](docs/tls.md) · [示例清单](config/sites.example.json)

Windows PowerShell 7.2+、JDK 21、Python 3、Maven 和已准备好的本地模型及 DJL 缓存。在仓库根目录执行。示例与旧演示共用 19093，先停止旧演示。

```powershell
.\scripts\multisite-demo.ps1
.\scripts\multisite-demo.ps1 Sites
.\scripts\multisite-demo.ps1 Compare
.\scripts\multisite-demo.ps1 Stop
```

## 阶段 12B

[模式 C 客户会话与远程授权](docs/remote-authorization.md)复用客户登录。在根目录使用 PowerShell 7.2+，需要 JDK 21、已有本地模型及 DJL 缓存。首次运行可用 `.\scripts\education-demo.ps1 -Mode C`。已有 12A 环境需先重新 Build。

```powershell
.\scripts\education-demo.ps1 Start -Mode C
.\scripts\education-demo.ps1 Compare -Mode C
.\scripts\education-demo.ps1 PermissionDemo -Mode C
.\scripts\education-demo.ps1 Stop
```

## 阶段 12A

新增[独立教育科研业务系统](examples/education-server/README.md)及[接入、验证和性能记录](docs/education-integration.md)。两个正式 JAR 分别启动。执行下列命令前，使用 JDK 21 分别在根目录和 examples/education-server 构建，或在根目录运行 `.\scripts\education-demo.ps1 Build` 和首次 `.\scripts\education-demo.ps1 Init` 生成本地账户及密钥。

模式 A 保留客户登录。在两个独立 PowerShell 窗口分别从仓库根目录执行。

```powershell
# 窗口一
Set-Location examples/education-server
java -jar target/education-server.jar
# 窗口二
java -jar ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar config/proxy-education.example.properties
```

模式 B 使用 Ensure 认证和本地模型。需要 `mvn -Pai clean verify` 的代理和已初始化的独立服务凭据。先停止模式 A，再分别执行以下命令，Ctrl+C 结束手动启动的进程。

```powershell
# 窗口一
Set-Location examples/education-server
java -jar target/education-server.jar --education.internal-key=local/service.key
# 窗口二
$env:DJL_OFFLINE='true'
$env:RUST_FLAVOR='cpu'
$env:DJL_CACHE_DIR=(Resolve-Path ml/runs/onnx-11c/djl).Path
java -jar ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar config/proxy-education-ai.example.properties
```

## 阶段 11D

已完成最小管理端、固定上游 HTTP 反向代理、请求检测、规则热更新、单机限流、封禁、异步审计和基于业务属性的 JSON 字段脱敏。代理可选择在授权后对指定自由文本调用本地 NER 和上下文分类。[AI 演示与验证](docs/ai-inference.md)使用虚构数据和服务端测试身份。默认关闭 AI 和认证。可选[本机账户、会话与项目授权演示](docs/auth.md)通过实际登录在同一接口对照五个账户。

| 模块 | 当前内容 | 后续职责 |
| --- | --- | --- |
| ensure-contracts | 规则、安全事件、候选文本、敏感实体与脱敏决策 | 公共配置与更多跨模块契约 |
| ensure-engine | 请求检测、限流封禁、批量字段处理、实体合并和属性脱敏决策 | 业务授权适配 |
| ensure-proxy | HTTP 代理、本地认证与会话、异步过滤链、审计、JSON 字段处理及有界推理调度 | 外部事件发布 |
| ensure-config | 共享站点配置解析、规则与策略校验、回执契约 | 保持管理端与代理校验一致 |
| ensure-admin | 管理会话、配置发布、审计和分钟统计 | 单机管理后端 |
| ensure-ui | Vue 3 总览、站点、规则、发布及操作审计 | 通过 console profile 打包 |
| [ensure-inference](ensure-inference/README.md) | 本地 CPU ONNX 级联推理、命令行演示及跨语言复验 | 持续验证部署一致性 |

## 环境及构建

使用完整 JDK 21、Maven 3.9.x、UTF-8。已验证 Maven 3.9.6、Spring Boot 3.5.16、JUnit Jupiter 5.12.2。Spring Boot 3.5.x 已结束开源维护，部署前需复核版本，见[技术决策](docs/decisions.md)。

在根目录打开 PowerShell，先检查 Maven 的 Java version。若需切换，可在本终端执行以下两行，路径按本机安装位置调整。

```powershell
$env:JAVA_HOME = 'G:\JDK21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
```

正常构建并查看实际依赖。

```powershell
java -version
javac -version
mvn -version
mvn clean verify
mvn dependency:tree
```

本机原有 HTTP 镜像曾连接超时。遇到同样问题时可用以下已验证的替代命令，按需调整本地缓存路径。-gs 为本次调用选择全局设置文件，不改动 Maven 安装目录。首次构建需要联网下载公开依赖。

```powershell
mvn clean verify -gs .mvn/central-settings.xml "-Dmaven.repo.local=G:\MAVEN_REPOSITORY" -B -ntp
mvn dependency:tree -gs .mvn/central-settings.xml "-Dmaven.repo.local=G:\MAVEN_REPOSITORY" -B -ntp
```

## 反向代理

先用 JDK 21 构建。在项目根目录使用 PowerShell 启动，以下两条启动命令任选一条。默认配置位于 [proxy.properties](ensure-proxy/src/main/resources/proxy.properties)，第二条命令传入完整的外部 UTF-8 文件，路径可替换。

```powershell
$jar = '.\ensure-proxy\target\ensure-proxy-2.0.0-SNAPSHOT.jar'
& "$env:JAVA_HOME\bin\java.exe" "-Dstderr.encoding=UTF-8" -jar $jar
& "$env:JAVA_HOME\bin\java.exe" "-Dstderr.encoding=UTF-8" -jar $jar .\ensure-proxy\src\main\resources\proxy.properties
```

默认监听 `127.0.0.1:18080`，转发到 `http://127.0.0.1:19090`。只使用可信的配置文件，端口取 1 至 65535。上游必须独立启动。可从另一个终端用合成数据检查转发。

```powershell
curl.exe -i "http://127.0.0.1:18080/probe?k=one&k=two"
```

上游未启动时预期返回 JSON 502。按 Ctrl+C 停止监听，最多等待在途请求 10 秒，再关闭客户端连接与上游池。无需手动启动模拟服务即可运行集成测试。

```powershell
mvn -pl ensure-proxy -am verify -gs .mvn/central-settings.xml "-Dmaven.repo.local=G:\MAVEN_REPOSITORY" -B -ntp
mvn -pl ensure-proxy -am dependency:tree -gs .mvn/central-settings.xml "-Dmaven.repo.local=G:\MAVEN_REPOSITORY" -B -ntp
```

- 支持 HTTP/1.1 的 GET、POST、PUT、DELETE、PATCH、OPTIONS 和 HEAD。只接受以斜杠开头的路径，不跟随上游重定向，不支持 CONNECT 或协议升级。旧 properties 入口保持 HTTP，HTTPS 使用 --sites 入口。
- 请求和响应按字节聚合，默认分别限制为 1 MiB 和 2 MiB，超限返回 413 和 502。不适合大文件及流式下载。仅处理 identity，压缩请求返回 415，压缩上游响应返回 502。
- 默认连接超时 3000 ms，上游读空闲超时 5000 ms。上游总等待上限为两者之和。请求和响应过滤链各自使用响应超时，超时返回 504。
- 访问日志只输出站点 ID、代理生成的请求 ID、方法、配置的接口标识（缺省为 `-`）、状态和耗时。日志不输出原始 URI。

## 外部规则和热更新

从项目根目录运行时，默认读取 [config/rules.json](config/rules.json)。规则文件独立于 JAR，部署时需一并提供。外部 proxy.properties 也需包含以下三项。

| 配置 | 默认值 | 含义 |
| --- | --- | --- |
| rules.path | config/rules.json | 相对路径基于启动进程的工作目录。Windows 绝对路径可写成 E:/Ensure/ensure-waf-v2/config/rules.json |
| rules.reload-enabled | true | false 时只在启动时读取 |
| rules.reload-interval-ms | 3000 | 每次检查结束后到下次检查的间隔，取正整数毫秒 |

规则文件使用 UTF-8，最大 256 KiB。根对象必须包含正整数 version 和 rules 数组，最多 64 条。每条规则按示例完整填写所有字段，包括 enabled、priority、description、queryTarget 和 allowedIps。禁止重复属性、未知属性、错误类型、重复 ID 和不支持的正则。显式空数组或全部禁用会使启用数量为 0，加载失败不会自动清空规则。

修改时提高 version，建议先写同目录临时文件再原子替换。启动校验失败会停止启动。运行中只有更高版本且通过校验的配置才生效，文件缺失、损坏或版本未提高时继续使用旧快照。修复文件后自动重试。恢复旧规则内容也需要赋予更高版本。版本和统计仅在本次进程内有效。

## 单机限流、封禁和审计

默认配置和省略 `rateLimit`、`ban` 的旧配置均关闭这两项功能。启用默认参数后，同一 IP 在 30 秒内可请求 100 次。第 101 次返回 429，同时首次封禁 60 秒。封禁期间访问任何接口均返回 403。仅启用限流时不会封禁，仅启用封禁时没有新增违规来源。

本地验证时，在外部 proxy.properties 中将 `rules.path` 指向 [config/rules-rate-limit.example.json](config/rules-rate-limit.example.json)，按上文第二条启动命令加载该文件。启动本地模拟上游后，30 秒内按顺序请求 `/sample` 两次、`/second` 一次、`/sample` 一次、`/second` 一次。前三次转发，第四次返回 429 和 `Retry-After: 60`，第五次返回 403。

- `scope=IP` 仅按连接 IP 计数。`IP_ROUTE` 还按 `routes` 中精确匹配解码路径的接口标识分组。相同标识共享配额，未配置路径统一归入 `other`。最多 256 个路径，标识限 1 至 64 个英文字母、数字、点、下划线或短横线，保留 `other`。
- `windowSeconds` 为 1 至 86400，`maxRequests` 为 1 至 10000，`maxTrackedKeys` 为 1 至 100000。后两项乘积最多 400 万。键满时新键返回 429，建议 1 秒后重试，不计违规。
- `baseBanSeconds`、`maxBanSeconds`、`historyTtlSeconds` 均为 1 至 31536000 秒，基础时长不得超过上限。默认按 60 秒乘违规次数递增，最多 3600 秒，自上次新增封禁起保留历史 24 小时。`maxTrackedIps` 默认 10000，范围 1 至 100000。历史表满时新 IP 仍受限流，但不新增封禁。
- 提高版本仅修改普通规则会保留计数和封禁。**任一限流或封禁参数变化会一起清空窗口、封禁和历史**。非法配置保留原策略和状态。重启会清空内存状态。
- proxy.properties 可选 `audit.queue-capacity`，启动时读取，范围 1 至 65536，默认 1024。队满丢弃新事件并计数。审计仅输出本地事件元数据，不持久化。

## JSON 响应保护

默认关闭。使用 JDK 21 构建后，可在根目录加载[独立示例配置](config/proxy-json.example.properties)。上游需在本机 19090 端口的 `/education` 返回 [虚构教育科研样例](ensure-proxy/src/test/resources/education.json)。

```powershell
java -jar .\ensure-proxy\target\ensure-proxy-2.0.0-SNAPSHOT.jar .\config\proxy-json.example.properties
```

在另一终端执行 `curl.exe -i http://127.0.0.1:18080/education`。独立运行时会将学生姓名、学号、邮箱和前两条项目描述统一替换为 `[已隐藏]`。模拟替换处理器仅用于自动化测试。执行 `mvn -pl ensure-proxy -am test` 可连同本机随机端口上游一起验证，无需手动启动服务。

响应配置从 UTF-8 的 proxy.properties 在启动时读取，变更后需重启。规则文件的版本轮询不修改响应配置。

| 配置 | 默认值 | 作用 |
| --- | --- | --- |
| response.enabled | false | 开启时必须配置保护路由 |
| response.routes | {} | JSON 对象，每个键为路由，值为必需字符串字段的指针或数组通配模板列表 |
| response.max-depth | 32 | 根容器深度为 1，最高 128 |
| response.max-nodes | 20000 | 根、容器和所有值各计一次，上限 100000 |
| response.max-fields | 128 | 同时限制路由模板数和每次响应展开后的字段总数，上限 1024 |
| response.max-text-length | 8192 | 单个候选文本的 Unicode 码点数 |
| response.max-total-length | 65536 | 当前响应全部候选文本的码点总数 |
| response.timeout-ms | 2000 | 解析到重建的总时限，同时受代理响应过滤链超时约束 |
| response.failure-mode | ERROR | FAILED 默认返回 502，HIDE 只隐藏明确返回 FAILED 的字段 |

路由按去掉查询串、解码一次的路径精确匹配。**仅保护显式配置的路由与字段**。固定 JSON Pointer 的数组下标从 0 开始，只覆盖指定位置。统一隐藏示例使用固定下标。数组长度可变时请使用动态脱敏示例中的通配模板。

- `/data/projects/*/name` 中的独立 `*` 段是本项目的数组扩展语法，每条模板至多一处，只匹配数组元素。普通对象的属性名恰好为星号时在配置中写作 `~2`，例如 `/data/~2`。原有 `~1` 表示斜杠，`~0` 表示波浪号，`~02` 表示字面量 `~2`。属性名中的非独立星号仍为普通字符。
- 固定路径和通配路径可以并用，但同一字段不能重复覆盖。缺少必需属性、结构异常、非字符串或展开超限时整次响应返回 502。空字符串有效。空数组不产生记录，其他字段仍正常处理。动态策略没有任何候选时仍需通过根资源授权。

保护路由仅接受 UTF-8 的 `application/json` 或 `application/*+json`，允许省略 charset。拒绝压缩正文、分段内容、重复属性、无效结构及缺失或重复的结果。失败返回受控 502，超时返回 504。HEAD、204、205、304 无正文，跳过批处理。普通路由沿用代理的编码及大小限制。

## 动态脱敏

动态策略使用[独立代理配置](config/proxy-masking.example.properties)和[脱敏策略文件](config/masking-policies.json)。与上面的统一隐藏示例分开运行。在项目根目录执行以下命令。

```powershell
java -jar .\ensure-proxy\target\ensure-proxy-2.0.0-SNAPSHOT.jar .\config\proxy-masking.example.properties
```

动态配置要求开启响应保护，并通过 `masking.path` 指定 UTF-8 策略文件。相对路径基于启动目录。未设置 `auth.path` 的命令行入口没有可信业务身份，在本地上游返回合规示例 JSON 时，访问 `/education` 会得到 403。客户端自行声明的身份、角色和成员关系不生效。未配置 `masking.path` 时保留原有的统一隐藏模式。

本地验证可运行 `mvn -pl ensure-proxy -am test`。其中 `MaskingIntegrationTest` 启动随机端口的上游与真实代理，通过服务端注入的测试授权方切换属性。以下结果基于同一份虚构 JSON，测试身份没有接入真实认证系统。

| 模拟场景 | 学号 | 第一条项目名 | 第二条项目名 |
| --- | --- | --- | --- |
| 普通查看 | 保留首尾各两位 | [科研项目] | [科研项目] |
| 第一条项目的成员 | 保留首尾各两位 | 原项目名 | [科研项目] |
| 获得完整字段权限并允许查看 | 完整 | 原项目名 | 原项目名 |
| 导出或外部共享 | [已隐藏] | [已隐藏] | [已隐藏] |

- `fields` 声明整字段类型，`textPaths` 声明自由文本。两者互斥，合并后必须与 `response.routes` 的模板完全一致。示例对所有项目的 `name` 和 `description` 分别执行整字段和自由文本保护。改变保护范围、字段分类或类型需同步修改配置并重启。
- `freeTextMode` 默认 `STRICT`。当前识别器无法证明已覆盖全部敏感内容，自由文本统一整字段隐藏。即使识别成功、命中邮箱或拥有完整查看权限，也不能凭此保留未识别的上下文。结构化字段继续按权限和策略处理。
- **仅用于实验**的 `ENTITY_ONLY` 必须在脱敏策略文件中显式指定并提升版本。它按识别区间处理，可能泄露未命中的姓名、项目等上下文。未检出实体、识别不完整、异常、区间冲突或策略拒绝仍会隐藏整个字段。恢复 `STRICT` 也需提升版本。
- `masking.path` 与 WAF 规则文件共用轮询开关和间隔，各自独立递增版本。策略文件最大 256 KiB。启动校验失败时停止，运行时拒绝无效、同版或低版本更新。禁用策略或没有匹配规则时不授予明文权限。路由和保护指针变化仍需重启。
- 策略匹配、冲突处理及审计约束见[架构文档](docs/architecture.md)。

## 本地检测验证

默认 JSON 中的三条合成规则仅用于验证链路。路径 `/__ensure_demo_block__` 会被拦截。以下请求先产生参数告警，再因正文标记返回 403，无需启动上游。

```powershell
curl.exe -i -H "Content-Type: text/plain" --data "ENSURE_DEMO_BLOCK" "http://127.0.0.1:18080/probe?k=ENSURE_DEMO_ALERT"
mvn -pl ensure-engine -am test -gs .mvn/central-settings.xml "-Dmaven.repo.local=G:\MAVEN_REPOSITORY" -B -ntp
```

正文检测适用于 JSON、表单和纯文本，按 charset 解码，默认 UTF-8。JSON 按文本匹配，表单另做一次 URL 解码。其他媒体类型不做正文匹配。proxy.max-request-size 必须为 1 至 1048576 字节，超过引擎上限会拒绝启动。更多约束见[架构文档](docs/architecture.md)。

### 基础 Web 规则与效果复测

默认的三条演示规则保持不变。要单独使用 [26 条基础防护规则](config/rules-security.example.json)，在外部代理配置中设置 `rules.path=config/rules-security.example.json`，从项目根目录启动。该文件独立加载，不与默认文件合并。修改内容后提高版本号，代理在下次轮询成功时切换。

使用 JDK 21 在根目录运行以下测试。它自行创建随机端口的回环代理和模拟上游，只修改临时规则副本。已缓存依赖的本机可在命令末尾追加 `-gs .mvn/central-settings.xml "-Dmaven.repo.local=G:\MAVEN_REPOSITORY" -B -ntp -o`。

```powershell
mvn -pl ensure-proxy -am test -Dtest=SecurityRulesIntegrationTest "-Dsurefire.failIfNoSpecifiedTests=false"
```

该参数允许依赖模块没有同名测试。控制台的 `category TP FP TN FN` 表按请求统计规则命中、告警和真实阻断。参见[合成样本](ensure-proxy/src/test/java/com/ensure/proxy/SecuritySamples.java)、[统计口径](docs/architecture.md#阶段-072-基础-web-规则与评估)和[本轮实测](docs/progress.md)。示例只覆盖有限的风险特征，教学材料也可能触发告警。

## 管理端启动与关闭

构建成功后，在 PowerShell 中用 JDK 21 运行以下命令。

```powershell
& "$env:JAVA_HOME\bin\java.exe" -jar .\ensure-admin\target\ensure-admin-2.0.0-SNAPSHOT.jar --server.address=127.0.0.1 --server.port=0
```

在日志中找到 Tomcat 实际端口，访问本机该端口的根路径。当前未注册业务路由，预期 HTTP 404。按 Ctrl+C 停止，查看关闭日志。自动测试也会使用随机端口，检查真实 HTTP 响应和应用上下文关闭状态。

## 工程文档

- [08D 离线合成数据、分组切分与人工复核](dataset/README.md)
- [09A–09B 中文 BERT 本地环境、NER 微调与离线推理](ml/README.md)
- [协作规范](AGENTS.md)
- [架构与处理流程](docs/architecture.md)
- [开发路线](docs/roadmap.md)
- [技术决策](docs/decisions.md)
- [验证与进度](docs/progress.md)
