# 12A 独立业务系统接入

本页记录 12A 的模式 A、B。使用现有客户会话动态脱敏时请参阅 [12B 模式 C](remote-authorization.md)。模式 C 有独立演示库和新的目录契约，不会自动将模式 A 的任意接口变成受保护接口。

`客户端 → 127.0.0.1:18083 ProxyApplication → HTTP → 127.0.0.1:19093 EducationServer → H2`

两个独立可执行 JAR，两个 JVM。客户系统负责数据库、用户和业务权限，不调用 Ensure。测试类不在部署路径上。只处理虚构数据。

## 运行

从仓库根目录执行。需要 Windows、PowerShell 7.2 或更高版本、JDK 21、Maven、Python 3.10+ 标准库。Python 只做本机进程控制和 HTTP 验收，不参与代理或在线推理。可指定 `-Jdk`、`-Repository`。脚本只在本进程临时设置 Java 环境并恢复。模式 B 另需已有 11A 部署目录及 11B 的本机 DJL 分词器缓存。可传 `-ModelDirectory` 和 `-DjlCache`，默认分别使用 models 和 DJL_CACHE_DIR 或 ml/runs/onnx-11c/djl，全程离线加载。

```powershell
# 一键构建、初始化、启动和项目对照，保留两个服务
.\scripts\education-demo.ps1
.\scripts\education-demo.ps1 Read -User member01 -Resource projects -Size 6
.\scripts\education-demo.ps1 Compare -Resource students
.\scripts\education-demo.ps1 Stop

# 分步操作。默认 Build 含 AI，兼容两种模式；只有模式 A 可仅构建默认代理
.\scripts\education-demo.ps1 Build
.\scripts\education-demo.ps1 Init
.\scripts\education-demo.ps1 Start -Mode A
.\scripts\education-demo.ps1 Read -Mode A -Resource students -User student01
.\scripts\education-demo.ps1 Stop
.\scripts\education-demo.ps1 Start -Mode B -ModelDirectory .\models
Invoke-RestMethod http://127.0.0.1:18083/health
.\scripts\education-demo.ps1 Compare
.\scripts\education-demo.ps1 Stop
# 以下命令独占两个端口，各自启动和关闭服务，均需 AI 构建
.\scripts\education-demo.ps1 Verify
.\scripts\education-demo.ps1 Benchmark
```

Init 不覆盖既有数据。仅显式 Rebuild 才清空并重填本地示例表。客户凭据及库在 examples/education-server/local，网关账户、代理凭据、Windows 当前用户 DPAPI 加密的演示客户端凭据、进程记录、日志和运行副本在 config/local/education。不要共享这两个目录。Read 自动完成所选账户登录并读取单个列表，Compare 额外以客户管理员回读原始数据。若想用浏览器或 Postman 自选口令，可在全新独立客户目录按[业务说明](../examples/education-server/README.md)交互初始化并运行模式 A。脚本不会输出令牌、口令或服务密钥。

Stop 核对脚本登记的 PID 和创建时间，通过本实例随机停止文件请求正常关闭。异常中断后可再次执行 Stop。不会依据端口终止进程。若端口冲突，先检查原进程。不要并行运行多套脚本，也不要在运行期间重新打包。

## 接入契约

**模式 A** 使用 config/proxy-education.example.properties。认证和响应处理关闭。普通端到端头、Authorization、Cookie 和 Set-Cookie 透传，逐跳头清除，Host 由固定上游重建。客户负责会话和记录授权。请求仍经过 WAF，正常响应包括非 JSON 走原有有界转发。客户身份没有转换为网关身份。

**模式 B** 使用 config/proxy-education-ai.example.properties。客户端调用 POST /auth/login 获取 Ensure Bearer，通过 GET /api/internal/projects 或 /api/internal/students 访问。/auth/me 和 /auth/logout 由网关处理。未配置 /api/ 路径拒绝，/health 仍透传。网关不把 Bearer 或浏览器 Cookie 转交客户。只为已认证的精确受保护 GET 注入 X-Upstream-Key，忽略客户端同名值，清除同名响应头，禁用重定向。凭据文件第一行是与固定上游完全一致的源地址，第二行是随机服务密钥。服务密钥在两端分别存储，终端用户不持有。HTTP 和未加 Secure 的 Cookie 仅用于本机，生产需 TLS、服务身份认证、隔离的网络与密钥保管。

- auth-education.example.json 的成员和 published 是可信配置副本。项目列表以稳定 projectId 逐记录绑定，拒绝缺失、重复和未知 ID。配置变更需要同步客户目录并重启。学生目录使用 education.read 的列表级脱敏权限，不继承客户个人记录权限。两个同名账户没有共享会话或口令。
- 响应路由声明的指针必须与 masking-education.example.json 中 fields、textPaths 一致。数组下标只用于定位，嵌套学院、学号、姓名、邮箱和手机分别保护。手机号整字段隐藏。项目列表只输出 ID 和描述，避免从另一份标题取得原文。详情和成员接口不在内部路由范围。
- 示例显式选择 ENTITY_ONLY + HYBRID，模型只能收紧业务授权，漏识别仍可能保留未识别片段。多个项目无法逐提及授权时保持保守保护。AI 失败或超时隐藏字段，响应结构异常拒绝返回原始正文。默认配置仍为 AI 关闭、STRICT。没有授予模型身份或权限判断能力。
- 接入其他客户时先校准固定上游、HTTP 方法、编码、容量和超时。模式 A 可直接保留符合现有代理约束的客户登录。模式 B 需要对接只读接口、服务密钥、权威身份和资源目录，调整稳定 ID 读取及 JSON Pointer，复核所有可能重复出现的字段。未配置字段不会自动保护。当前仅支持单一固定 HTTP 上游，不含 HTTPS、WebSocket、压缩正文、跨站登录和多租户。

## 验收方法

Verify 在本机比对客户原始记录、代理响应与再次查询的数据库记录。按代理请求 ID 对照异步事件，并比较客户 /health 请求计数差值。限流验证只对运行副本临时启用 2 秒窗口、2 次配额、2 秒封禁。发布更高版本、写入无效配置、确认旧规则仍生效、再恢复有效配置。最后检查两端日志及端口。异常测试使用独立短会话、错误服务密钥、缺失模型和 1 ms 超时配置，不更改原始配置。

## 独立部署实测

额外的八项目权限核验中，有一次请求超过原有 1000 ms 推理预算，八条描述均被隐藏，审计为 TIMEOUT。这次请求在下面的 40 组计量范围之外。没有调大超时或修改模型。八条记录是分页上限，不能保证在该时限内完成推理。

两端均为 127.0.0.1、JDK 21，模型使用 ONNX Runtime CPU 1.17.3。每个场景先校验一份响应，再预热 8 次，计量 100 次。每个并发工作线程复用 HTTP 连接。测量从发送请求到客户端完成 JSON 解析和结果校验，分位数采用最近秩。每组结束时通过 Windows GetProcessMemoryInfo 读取 WorkingSetSize，单位 MiB，合计为两进程之和，可能重复计算共享页。模型初始化计时覆盖 openAi，不含整个 JVM 启动。

[40 组原始汇总](education-performance.csv)中的 A 为客户直连，B 为代理空规则集（仍有通用过滤调度），C 启用安全规则，D 叠加本地认证及规则脱敏，E 为认证和 AI 联合脱敏。A 至 C 使用客户管理员会话，D 至 E 使用网关 student01 访问同一数据投影。D 的 STRICT 自由文本隐藏、整字段手机隐藏属于预期策略。E 对比经验证的预热响应，意外的自由文本隐藏计回退，其他不一致或非成功状态计错误。有效吞吐量为正常完成数除以整组计量墙钟秒数，登录、预热、启动不计入。

40 组计量共 4000 次，正常 4000，回退和错误各 0。AI 初始化 5488 ms。并发 4 访问四条项目时，AI 组 P50/P95/P99 分别为 232.47/250.13/258.74 ms，有效吞吐量 17.53 次/秒。四条学生记录为 445.46/516.64/527.57 ms，8.92 次/秒。数据仅代表本机短时回环测试，不作为生产容量承诺。首次执行计量工具在预热前遇到 HTTPConnection 上下文管理错误，修正连接释放后完整重跑。

前四条项目中，student01 和 teacher01 仅能明文查看 P001，member01 另见 P002，member02 另见 P003，admin01 均可见。P005 与 P002 同名但无相应成员授权，P006 即使模型判断已公开，业务未确认时也仍替换。新样本 P008 的“溪桥实验”实际被识别为机构并替换，说明实体类型仍可能误判。不得把示例当作完整识别保证。

中文和特殊符号检索均为直连及代理 200。SQL、XSS、连续上溯样本直连 200，代理 403，命中 RULE_BLOCK 且上游增量 0。单层相对路径、多行参数命中 RULE_ALERT，代理 200 且上游增量 1。限流与封禁分别返回 429 和 403，均未到达客户服务，到期后恢复 200。
