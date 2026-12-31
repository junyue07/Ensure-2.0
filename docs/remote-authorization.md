# 12B 客户会话与远程资源授权

| 模式 | 身份与资源来源 | 响应处理 |
| --- | --- | --- |
| A · PASSTHROUGH | 客户系统管理会话与原业务访问 | 请求防护，业务响应透传 |
| B · LOCAL | 网关账户、Bearer 和本地项目目录 | 保护配置的内部只读接口 |
| C · REMOTE（CUSTOMER_AUTH） | 客户 SCHOOL 会话、实时角色和资源查询 | 批量授权后保护客户目录 |

模式 C 不加载网关账户或成员文件，也不签发登录凭据。客户端只需 POST /api/auth/login 一次，后续携带客户签发的 HttpOnly、SameSite=Strict 会话。注销 POST /api/auth/logout 还需 X-CSRF。脚本的不同 Read 命令各自重新登录，PermissionDemo 中的三次读取复用同一登录会话。

## 运行与验证

使用 Windows、JDK 21、PowerShell 7.2+、Maven、Python 标准库、已有 ONNX 部署及离线 DJL 缓存。根目录运行以下命令。已有 12A 凭据可复用，首次仅初始化 C 时不生成网关账户。

```powershell
.\scripts\education-demo.ps1 Build -Mode C
.\scripts\education-demo.ps1 Init -Mode C
.\scripts\education-demo.ps1 Start -Mode C
.\scripts\education-demo.ps1 Compare -Mode C
.\scripts\education-demo.ps1 Read -Mode C -User student01
.\scripts\education-demo.ps1 Read -Mode C -User member01
.\scripts\education-demo.ps1 Read -Mode C -Resource students -User teacher01
.\scripts\education-demo.ps1 PermissionDemo -Mode C
.\scripts\education-demo.ps1 Stop
.\scripts\education-demo.ps1 Verify -Mode C
.\scripts\education-demo.ps1 Benchmark -Mode C
```

Verify 和 Benchmark 独占两个端口，结束自动关闭。Benchmark 包含模式 B 对照，若只初始化过 C，先运行 Init -Mode B 补充 B 的本地演示账户。日常运行 C 无此依赖。脚本只在客户端编排，不运行推理服务。账户口令、服务密钥、控制文件和日志留在忽略目录。勿在真实业务库启用演示控制。

手动运行时，先按上方初始化凭据，分别在两个终端从根目录启动。下列命令不开启权限修改功能。

```powershell
# 终端一
Set-Location examples/education-server
java -jar target/education-server.jar --education.catalog=true --education.internal-key=local/service.key "--spring.datasource.url=jdbc:h2:file:./local/catalog;TRACE_LEVEL_FILE=0"
# 终端二
$env:DJL_OFFLINE='true'
$env:RUST_FLAVOR='cpu'
$env:DJL_CACHE_DIR=(Resolve-Path ml/runs/onnx-11c/djl).Path
java -jar ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar config/proxy-education-remote.example.properties
```

## 客户接入契约

1. 在 [代理配置](../config/proxy-education-remote.example.properties) 指定 REMOTE、固定 HTTP 回环上游和绑定该地址的两行凭据文件。网关端口 18083，客户端口 19093。禁止重定向、自动重试和客户端选址。仅用于受控本机，跨主机部署需要加密传输和服务端身份校验。
2. [授权配置](../config/auth-remote.example.json) 声明会话 Cookie 名、精确公开路径、受保护 GET、资源类型、ID 字段、场景和固定内部地址。公共路径仅表示无需额外脱敏，原客户访问控制仍生效。未登记路径拒绝。重复、错误或冲突凭据拒绝。忽略自报角色、用户及服务头。只向授权服务发送指定 Cookie、服务密钥、请求 ID、必要协议头及资源描述。12B 仅支持 VIEW，导出和分享在模式 C 拒绝，已有模式 B 策略不变。
3. 客户目录需要服务凭据及用户会话。客户先按数据库可见性筛选记录，返回 data 数组和 X-Resource-Binding。绑定值由用户 ID、冒号和每次登录独立生成的随机标识构成，不能用它登录。网关在处理后删除该头。学生本人仅能读取本人记录；教师及管理员可读学生列表。项目目录的可见资格不授予原始详情访问权。
4. 网关按 [JSON 指针和脱敏策略](../config/masking-education-remote.example.json) 解析正文。向 POST /internal/security/authorize 发送 resourceType（PROJECT 或 STUDENT）、action（VIEW）和 resourceIds 字符串数组。不发送正文、姓名或角色。客户限制 4096 字节和 8 条，服务端再次确认当前会话、启用状态、角色和业务访问。每个非空批次通过一个参数化 SQL 查询资源，另有固定身份查询。空数组也必须验证会话。
5. 客户返回 requestId、binding、subject（userId、roles、permissions）以及 resources。每个资源含 resourceId、published、member、canView、canViewPlaintext。网关检查请求与身份绑定、ID 唯一性与集合全等，按 ID 回填各行字段，不依赖返回顺序。拒绝任一记录时拒绝整份响应。只有明确授权的明文资格能进入 KEEP，普通访问者还需要业务公开与语义公开同时成立。多项目文本无法区分授权时沿用保守策略。
6. 授权配置启动时固定。规则和字段策略继续使用受校验的不可变快照。示例自由文本为 HYBRID 与 ENTITY_ONLY，存在漏识别风险。规则对照为 RULE_ONLY 与 STRICT。未配置字段不会自动保护，接入时应逐项检查所有字段和嵌套副本。未支持任意 JWT、OAuth2、OIDC、SSO 或任意第三方会话协议。

## 故障保护与观测

授权专用连接池和非阻塞并发许可均为 8。连接 300 ms，整次授权上限 700 ms，实际读取最多 16 KiB。AI 预算 1000 ms，响应处理 2000 ms。取消时释放许可及连接，关闭时释放独立连接池。身份和授权均不跨请求缓存，角色与成员变化在下次业务请求重新读取。撤权不能追回已交付的数据。

| 类别 | 结果 |
| --- | --- |
| 未登录、过期、禁用、注销或会话冲突 | 401 |
| 客户拒绝、资源拒绝 | 403 |
| 资源集合、身份绑定、授权 JSON 或大小异常 | 502 |
| 授权端不可用、错误状态、过载 | 503 |
| 连接或响应超时 | 504 |
| 模型失败、超时 | 按已有策略隐藏受影响字段 |

requestId 关联客户拒绝、授权结果与 WAF、脱敏事件。remoteStats 及关闭日志提供授权尝试、成功、认证失败、权限拒绝、超时、服务错误、协议错误、资源量、累计耗时、在途量和保护性回退计数。脚本额外开启模型批次耗时日志。内部计数查询要求服务凭据和客户管理员会话。

权限实验只在 local/catalog 隔离库启用固定变更操作。请求必须直接到达客户进程，并验证服务身份、管理员会话及防跨站令牌。管理会话不用于代替 student01 的读取。脚本在 finally 中撤销演示变更，账户版本递增使禁用前的会话持续失效。权限实验记录写入本地 config/local/education/membership.json。

## 12B 验收方式与限制

正式 JAR 通过 IPv4 回环访问，使用合成数据。角色和资源权限更新不用重启代理或改写配置。P002 对 student01 在加入前、加入后、移除后依次返回“项目[科研项目]尚未公开。”、“项目云帆工程尚未公开。”、“项目[科研项目]尚未公开。”。其他三条记录不变。P001 撤销业务公开属性时隐藏项目名，恢复后重新显示。其余三条即使业务标为可公开，仍按未公开、计划公开和未知语义替换。审计按每次响应的请求 ID 检查四个语义状态。

并发测试和同一 HTTP 连接切换五个客户会话时，前四条目录中学生和教师仅见 P001 明文，两名成员分别额外可见 P002、P003，管理员可见全部四条。P005 与 P002 同名但成员不同。P006 的已公开语义没有覆盖业务未确认状态。列表翻转后仍按资源 ID 授权。客户登出、角色撤销、禁用及重新启用、错密钥、普通通知查询、真实数据库回读在 Verify 中检查。

代理单元测试使用本机随机端口响应端验证授权服务 401、403、500、重定向、响应超时、无法连接、协议异常、超限、并发拒绝、取消及恢复。连接超时通过注入 Netty ConnectTimeoutException 检查分类，未在外网制造连接超时。实际服务拒绝和异常授权响应不会切换为本地或匿名权限。

性能测量按 A 直连、B 客户透传加请求防护、C 本地授权加 AI、D 远程授权加规则、E 远程授权加 AI 排列。字母表示对照组，不是启动模式。前两组用客户管理员读取相同原始投影，其余三组用教师身份。每种模式新启 JVM，组内复用连接。每组预热 8 次、计量 40 次。登录、查询计数和启动耗时不计入请求。使用最近秩，40 次样本的 P99 等于该组最大值，仅供本机短时观察。

按完整结果与已校验基准比较。规则组按策略隐藏自由文本属于正常完成。AI 非预期隐藏、拒绝和错误单列。有效吞吐量只计正常完成。分段时间来自网关单调时钟，auth 包含排队、请求序列化、内部往返、反序列化与权限校验，ai 为模型后端计算时间。延迟单位 ms，内存为组末工作集 MiB。calls 来自客户内部接口计数差。不同组 JIT、进程状态和 CPU 负载会变化，端到端分位数相减不能直接视为授权开销。

## 独立进程实测（2026-12-31）

[40 组完整结果](remote-performance.csv)共计 1600 次请求，全部正常完成，回退、拒绝、错误均为 0。D 与 E 组累计 640 次业务请求和 640 次授权调用。另用客户内部计数逐项核实 1、4、8 条项目都只触发一次批量授权和一次资源查询。隔离目录中只放置正式 JAR、模式 C 必需配置和脚本，引用原离线模型；没有网关账户文件、本地项目映射或 B 的配置。跨终端完成 Init、Start、Read、PermissionDemo、Compare、Stop。

| 四项目并发 4 | 总耗时 P50 / P95 / P99（ms） | 授权 P50（ms） | 推理 P50（ms） | 有效请求/秒 |
| --- | --- | --- | --- | --- |
| 直连 | 3.24 / 5.25 / 16.14 | — | — | 971.00 |
| 请求防护 | 8.40 / 11.72 / 27.91 | — | — | 453.35 |
| 本地授权 AI | 238.25 / 253.98 / 258.15 | — | 234.720 | 16.58 |
| 远程授权规则 | 7.44 / 25.66 / 26.26 | 2.942 | — | 376.39 |
| 远程授权 AI | 241.22 / 270.81 / 277.26 | 2.464 | 233.829 | 16.27 |

四项目并发 4 下远程 AI 的授权 P95 为 3.769 ms，客户与代理工作集分别为 269.6 和 1735.0 MiB。当前本机主要耗时来自推理，跨主机网络和客户数据库负载仍需另测。
