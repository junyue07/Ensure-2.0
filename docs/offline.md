# 羽戍 Ensure 本机离线演示 · 15A.1

## 直接运行

在 Windows x64 同一用户下使用 PowerShell 7.2+、JDK 21 x64（含 keytool）、Python 3.11+ x64 标准库。实测 PowerShell 7.7、JDK 21.0.1、Python 3.13.2。优先使用本机 G 盘的 JDK21，也可逐条传入 `-Jdk`。首次启动需要可写 NTFS 目录。运行独立于项目、Node、Maven、虚拟环境和系统模型缓存。

在运行目录执行，或从任意工作目录调用该目录中的 ensure.ps1。

```powershell
.\ensure.ps1 Check
.\ensure.ps1 Start
.\ensure.ps1 Status
.\ensure.ps1 Verify
.\ensure.ps1 Stop
.\ensure.ps1 Compare
.\ensure.ps1 Start
.\ensure.ps1 Verify
.\ensure.ps1 Stop
```

- 首启为本机用户生成 DPAPI 凭据、独立站点证书、两套合成业务库和控制台库。控制台只监听 [127.0.0.1:18090](http://127.0.0.1:18090/)。需要个人演示登录时，在 Start 后使用 `SetupUser` 设置新的安全管理员账号及密码。不得复制已初始化的 state、口令或 CA。不要在同一个包上同时执行多个动作。
- 客户服务使用 19093、19094。代理使用 18084、18443。Verify 使用回环连接、原域名 SNI 和站点 CA，分别核对 jw.example.test 和 research.example.test。不要修改 hosts 或系统证书。Check 验证包摘要、运行环境、端口与已初始化证书，实际握手及模型共享加载在 Start 和 Status 检查。遇到端口冲突先核实原服务，脚本只发送本目录的停止信号。缺文件、摘要不符或证书过期请保留现场并另建新目录。
- 默认 STRICT。Verify 使用同一条记录，检查教师、客户管理员的学号展示差异、电话隐藏、备注整隐，学生查看四条科研描述，按 requestId 核对管理端追踪。未启动独立 AI 实验通道。
- 必须先 Stop 再 Compare。只使用一次性本机虚构客户、独立配置和数据库，结束自动清理。**ENTITY_ONLY 实验模式，存在部分或完整原文残留。** 中断后先 Stop。原仓库 admin-demo.ps1 和多站点演示仍按原示例策略运行，不与此包并行。
- 可选 Measure 在严格模式已启动后运行，独占约 11 分钟，结果在 state/strict/measure-*。仅供本机演示。用 Stop 停止全部本实例服务，重复执行安全。

## 在仓库构建和打包

本轮先用 Git 归档基线 24250f9，避免重写 14C 和 14D 清单所引用的 target 正式 JAR。从仓库根目录开始，使用尚不存在的 runtime/15a。要求本机已有锁定的 npm 和 Maven 缓存以及 JDK 21。运行包无需这些构建缓存。

```powershell
New-Item -ItemType Directory runtime/15a/build
git archive --format=tar 24250f9 -o runtime/15a/src.tar .mvn pom.xml ensure-admin ensure-contracts ensure-config ensure-engine ensure-proxy ensure-inference ensure-ui examples/education-server config scripts
tar -xf runtime/15a/src.tar -C runtime/15a/build
Push-Location runtime/15a/build
Push-Location ensure-ui
npm ci --offline --no-audit --no-fund
npm test
npm run build
Pop-Location
$opts = @('-o','-gs',"$PWD/.mvn/central-settings.xml",'-B','-ntp','-Dmaven.repo.local=G:/MAVEN_REPOSITORY')
mvn @opts -f examples/education-server/pom.xml clean verify
mvn @opts '-Pai,console' clean verify
Pop-Location
```

回到原仓库根目录，选择尚不存在的本机目录。已有交付包可直接运行，无需覆盖。Prepare 复用构建产物。

```powershell
python -B -X utf8 scripts/test_offline.py
.\scripts\offline.ps1 Prepare -BuildRoot runtime/15a/build -Destination '..\羽戍 Ensure 离线版'
```

包内 package.json 记录源基线、版本、来源、大小和 SHA-256。只收集 3 个正式 JAR、入口与辅助脚本、6 个公开模板、模型 11A.1 清单指定的资源和 DJL 分词器的 4 个 Windows DLL。代理使用 Java ONNX Runtime 1.17.3 与 DJL 0.42.0，CPU 共享模型，沿用 4 个工作线程、算子内 2 线程、队列 16、批上限 8、推理预算 1000 ms。DJL_OFFLINE=true，DJL_CACHE_DIR 指向包内 djl。只限本机按原许可使用，禁止分发权重。未物理断网。

## 历史口径核对

只读核对 [14D](../experiments/14d/README.md) 的 rows、summary、evidence 和 14B 离线预测。13D 的 admin-demo 经 multisite_demo.configure 读取 masking-education-remote.example.json，AI 双站演示沿用 ENTITY_ONLY。14C 的 plan.strict 在隔离副本改用 STRICT。二者的版本号相同不足以判断模式。

- 选择性 A 的 51/60 为改写 51、原样 0，B 的 48/60 为改写 46、原样 2。这里只表示未整字段隐藏。两组各 10 篇人工无目标，原样 0、改写 2、整隐 8、未交付 0。14B 离线 NER 在其中 8 篇无检出，14D 在线联合检测同 8 篇 EMPTY，另 2 篇有 NER 来源。全组各 60 篇中的上述两种空检计数各为 9。在线没有独立模型原始输出，不能用联合空检替代模型单独统计。
- A 应保护项目部分可见 5/56、完整可见 0/56。B 部分可见 3/43、完整可见 2/43。每组分别涉及 5 篇。B 应保留且实际完整保留 2/13。未合并分母，未重新推理留出集。

## 本机观测

交付目录初始大小 1,008,081,058 字节，含清单和忽略文件，未计首启后生成的数据。在中文空格路径上从其他工作目录启动。三轮均停止全部进程后重启，没有清空系统文件缓存。命令耗时包含清单校验，首轮还含证书和数据库初始化。应用就绪依次为两个 HTTPS 客户服务、双站代理、管理端，通过健康响应、共享模型加载日志和配置回执后再发出业务请求。首个受保护调用前代理推理计数均为 0。

|严格轮次|Check / Start 秒|教务 / 科研 / 代理 / 管理端就绪秒|教师首次 / 管理员随后 / 四项目毫秒|Stop 秒|
|---|---|---|---|---|
|新目录|2.54 / 37.93|3.95 / 3.93 / 6.09 / 4.74|218.54 / 102.90 / 163.47|4.93|
|重启|2.66 / 22.80|3.92 / 3.90 / 6.64 / 4.81|235.37 / 91.03 / 199.85|5.07|
|实验后重启|2.99 / 22.74|3.64 / 3.87 / 6.17 / 5.23|211.77 / 114.02 / 189.20|4.78|

三轮 HTTPS 及审计核对均通过，教师学号部分遮蔽、客户管理员保留，同一记录电话均隐藏。默认科研描述整隐，成员资格不改变 STRICT。重复 Start 复用进程，跨窗口停止、端口释放及重复 Stop 通过。临时副本缺 NER 模型及 19093 被占用时均拒绝启动，原服务保持运行。早期打包时发现 Python 多路径选择问题，另一次首次初始化后 Verify 局部变量遮蔽模块导致页面检查中止。已修正并在全新目录执行上表三轮。

第二轮停止后，Compare 独立执行 60.56 秒。P002 成员否、是、否和 P001 业务公开关、开、关均为替换、保留、替换。对应保留依据分别为 MEMBER 和 PUBLIC_ALLOWED，替换依据均为 NOT_PUBLIC。撤权返回 403，会议通知为 EMPTY 整隐。临时库已清理，两站恢复 STRICT。

另用隔离构建副本验证原 admin-demo 的 Init、Start、Sites、Login 和 Stop，仍沿用选择性模式。新入口 SetupUser 的安全输入在非交互重定向下超时，改用一次性测试进程模拟两次输入，真实创建账号、登录和查询当前用户均成功。交付目录未预置该账号。首次人工登录请在交互式终端启动后执行 `.\ensure.ps1 SetupUser`。

独立计量副本使用相同正式 JAR、模型、配置和 CPU 参数。四个 JVM 已启动后，先执行 Verify，另预热 4 次，均按预期交付。每次业务请求新建校验证书的 HTTPS 连接，计时含连接、读回和 JSON 解析，不含审计入库。学生接口取首条，科研接口取四条。按最近秩统计毫秒。正常交付要求客户端内容符合策略且有对应的允许、成功交付与 STRICT 审计。整隐数只计自由文本。

|场景|成功/请求|P50/P95|正常整隐字段|异常回退/超时/错误|推理批次|推理 P50/P95|
|---|---:|---:|---:|---:|---:|---:|
|学生并发 1|20/20|222.09/284.68|20|0/0/0|20|180.04/244.26|
|科研并发 1|20/20|485.88/594.72|80|0/0/0|20|428.77/521.56|
|学生并发 4|20/20|272.02/321.12|20|0/0/0|20|231.66/244.85|
|科研并发 4|20/20|605.24/660.98|80|0/0/0|20|578.47/600.69|
|每 5 秒交替，600 秒|120/120|168.10/306.39|300|0/0/0|120|143.45/260.23|

AiDispatcher 的 inferenceUs 记录后端推理区间，不含排队。严格整隐仍实际执行推理。计量期间 Edge 登录核对羽戍 Ensure 防御系统、首页请求 104 → 105、双站和六阶段审计追踪。教务审计 failures 为 2，页面提示不完整。预热及计量 204 个客户端 ID 均在分段和管理库中找到，丢弃、缺段、无效和截断均为 0。TraceSegments 的写入和状态更新等异常共用计数，确切环节未知。交付脚本增加健康提示及计量后自动对账。

低频段每 5 秒用 Windows GetProcessMemoryInfo 采集同一轮四 JVM 工作集，120 个采样点，单位 MiB。末段为第 480 秒起至末次采样的中位数。

|进程|开始|采样峰值|末段|末次|
|---|---:|---:|---:|---:|
|控制台|249.9|261.3|196.9|196.9|
|代理|1867.5|1896.7|893.5|895.6|
|教务|209.3|210.9|104.9|105.1|
|科研|256.6|260.9|49.3|49.3|
|逐时刻合计|2583.3|2608.4|1244.5|1246.9|

合计可能重复计算共享页，不代表独占物理内存。未拆分堆与原生内存，未计浏览器、PowerShell 和 Python 客户端。仅为短时观测，不能据此判断是否存在长期泄漏。
