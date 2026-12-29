# 开发进度

## 08B 教育科研合成数据 · 2026-12-29（本机日期）

- 在 [dataset](../dataset/README.md) 新增标准库生成、校验和抽样工具。试标回归 12 项通过，49 条试标的复核摘要匹配，仅用于回归及交叉查重。
- 新增 240 条待复核候选，单项目 96、双项目 48、非项目实体 48、无目标 48。项目提及 192 次，四种语境各 48 次。批内和与试标集的原文及规范化重复均为 0，12 对近似文本均为组内刻意对照。
- Python 3.13.2 数据测试 22 项通过。默认种子在两个空目录复跑，四份产物逐文件 SHA-256 相同。JDK 21 离线 mvn clean verify 通过 329 项，零跳过。已输出 [24 条复核清单](../dataset/batch-01/review.md)，未做正式切分或训练。

## 07.2 基础 Web 安全检测与评估 · 2026-12-29（本机日期）

- 新增 rules-security.example.json、SecuritySamples 和 SecurityRulesIntegrationTest，更新说明和路线。默认 rules.json、引擎、代理生产代码及脱敏策略未变。
- JDK 21 执行 mvn clean verify、运行时 dependency:tree 和专项 HTTP 测试均通过。全量引擎 98 项、代理 230 项、管理端 1 项，共 329 项通过，零跳过。临时规则从 v1 告警切到 v2 阻断，无效 v3 未覆盖 v2。审计事件和专项测试日志未检出所查合成敏感原文。
- 首轮 22 条规则命中 27 条风险样本。补充正文条件告警和参数内部连续上溯规则后，26 条规则均有命中用例。下表为最终全量构建中固定 56 条本机 HTTP 样本的实测结果。按请求计数，命中含告警及阻断。

| 类别 | TP | FP | TN | FN | Precision | Recall | F1 | FPR | 命中 | 告警 | 阻断 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| SQL 注入 | 7 | 0 | 24 | 1 | 1.0000 | 0.8750 | 0.9333 | 0 | 7 | 5 | 2 |
| XSS | 7 | 1 | 23 | 1 | 0.8750 | 0.8750 | 0.8750 | 0.0417 | 8 | 5 | 3 |
| 路径遍历 | 8 | 0 | 24 | 0 | 1.0000 | 1.0000 | 1.0000 | 0 | 8 | 2 | 6 |
| 异常参数 | 7 | 1 | 23 | 1 | 0.8750 | 0.8750 | 0.8750 | 0.0417 | 8 | 5 | 3 |
| 合计去重 | 29 | 2 | 22 | 3 | 0.9355 | 0.9063 | 0.9206 | 0.0833 | 31 | 17 | 14 |

24 条正常请求全部转发。脚本属性教学笔记和多行摘要各误告警一次。32 条风险请求中，15 条告警转发、14 条阻断、3 条未检出，分别涉及未覆盖的条件组合、标签属性及参数名控制字符。该组合成样本参与了规则调整，仅供回归比较。

## 07.1 动态脱敏安全边界加固 · 2026-12-29（本机日期）

- 新增 ProtectionPath，更新响应候选提取、策略快照、区间检查、动态配置与测试。支持有界数组通配和逐记录授权，默认 STRICT 隐藏自由文本，ENTITY_ONLY 需显式启用。
- 旧实现首批新增测试有 11 项失败，复现新增记录未保护、空数组误拒及邮箱命中后保留敏感上下文等问题。另复现并修复重复区间掩盖实体编号冲突。
- JDK 21 离线执行 mvn clean verify，引擎 98 项、代理 227 项、管理端 1 项，合计 326 项通过，零失败、错误或跳过。依赖边界检查通过。真实本地 HTTP 测试覆盖空数组至 12 条记录、项目换序、中间记录拒绝、异常结构、超限、模式与快照切换。测试日志未检出所查合成敏感文本。

## 07 动态脱敏策略引擎 · 2026-12-29（本机日期）

- 新增敏感实体与脱敏决策契约、engine/masking、独立策略与代理示例。复用 JSON 响应链、文件轮询和异步审计，支持格式与字段识别、逐记录属性授权、码点区间处理和策略热更新。
- 使用本地模拟授权和同一份虚构 JSON，验证普通查看、单项目成员、完整权限、导出及外部共享。无权访问记录时返回 403，超时返回 504。独立 JAR 不信任角色或成员请求头，受保护请求返回 403，普通路由原样转发。
- Windows 曾在测试中拒绝原子移动临时规则文件，测试写入端改为限时重试同一原子操作。JDK 21 离线 mvn clean verify 通过，引擎 96 项、代理 200 项、管理端 1 项，共 297 项，零失败、错误或跳过。依赖树显示引擎运行时仅依赖契约。验证四类脱敏事件，测试日志未检出所查合成敏感文本。
- 当前只有规则基线，未接入真实业务认证和模型。自由文本无法保证识别姓名或科研项目，明确字段应按整字段保护。

## 06 JSON 响应解析与字段处理引擎 · 2026-12-28（本机日期）

- 增加字段契约、FieldProcessor、FieldResults、ResponsePolicy、JsonFieldBatch、JsonResponseFilter、示例配置和测试。接入现有响应链，支持严格解析、批量异步处理、有界重建、缓存与校验头修正。默认关闭保护。
- JDK 21 离线执行 mvn clean verify。引擎 53 项、代理 184 项、管理端 1 项，合计 238 项，包括原有 165 项。零失败、错误或跳过。运行时依赖树核查通过，contracts 无外部依赖，engine 只依赖 contracts。
- 本机端到端测试一次提取 5 个字段，模拟器逆序返回后准确重建，超时返回 504 且无原文，断连取消待处理任务。独立 JAR 隐藏 5 个字段，返回 200 和 257 字节，普通路由原样转发。未接入模型或动态授权。

## 05 访问频率控制、动态封禁与异步安全审计 · 2026-12-28（本机日期）

- 更新 SecurityEvent、RuleRepository、代理适配器、配置、示例、测试及文档。新增 ratelimit 包和 AsyncAuditPublisher，支持单机精确滑动窗口、递增封禁、策略热更新、手动解封和内部统计。默认关闭限流与封禁。
- 本机模拟上游与独立 JAR 使用示例配置，连续返回 200、200、200、429、403。429 的 Retry-After 为 60 秒，只有前三次到达上游。另复现并修复极小响应上限把本地 429 改为 502 的问题。
- JDK 21 离线执行 mvn clean verify，引擎 48 项、代理 116 项、管理端 1 项，共 165 项通过，无失败、错误或跳过。已验证热更新、队列饱和、关闭排空和后台线程退出。引擎与代理 dependency:tree 均成功，引擎运行时仅依赖契约。
- 无未解决问题。单机状态不持久化，审计队满会丢弃新事件。阶段 06 尚未开始。

## 阶段 04 本地版本保存准备 · 2026-12-28

- 更新 Git 协作规范和忽略规则，保留示例配置，排除含构建产物的本地压缩包。JDK 21 离线执行 Maven clean verify 成功，135 项测试全部通过，无跳过。

## 04 动态规则管理与配置热更新 · 2026-12-28（本机日期）

- 更新代理配置、启动入口、事件适配器、RuleSnapshot、测试与文档，新增 config/rules.json。复现并修复发布异常改变决策和请求容量配置超限问题。支持严格 JSON 加载、内容轮询、版本保护与进程内状态查询。
- JDK 21 执行 mvn clean verify 成功。引擎 32 项、代理 102 项、管理端 1 项，共 135 项全部通过，未跳过。两份依赖树构建成功，引擎运行时仅依赖契约，代理使用父 BOM 管理的 Jackson Databind 2.21.4。
- 独立 JAR 初始无效 JSON 退出码 1。随后同一代理进程使用临时配置和本机模拟上游，版本 1 放行、版本 2 拦截、配置损坏保持拦截、版本 3 恢复放行，HTTP 状态依次为 200、403、403、200，上游收到两次请求。

## 03 WAF 安全过滤引擎 · 2026-12-28（本机日期）

- 更新 contracts、engine 和 proxy。接入五类检测、不可变规则快照、告警汇总、拦截和本地事件。回归测试先复现过滤器共享正文导致后续检测异常，再改为每个过滤器独立副本。
- JDK 21 的 mvn clean verify 通过。引擎 32 项、代理 51 项、管理端 1 项，合计 84 项，失败、错误、跳过均为 0。引擎单独测试通过。两份 dependency:tree 确认引擎运行时仅依赖 contracts，contracts 无依赖。
- 独立 JAR 本地合成请求依次触发 ALERT、BLOCK，事件共享请求 ID 和版本 1，HTTP 403 仅含通用错误和请求 ID。模拟上游测试确认拦截请求未转发。当前仅有合成示例规则。

## 02 HTTP 反向代理 · 2026-12-28（本机日期）

- 更新父 POM、ensure-proxy、README 和相关架构文档。实现固定上游 HTTP 转发、有界聚合、请求上下文、异步过滤链、统一错误、访问日志和独立 JAR。未实现具体安全规则。
- JDK 21 执行 mvn clean verify 成功。代理集成测试 36 项、配置测试 10 项、admin 原测试 1 项，合计 47 项全部通过，无跳过。修复了首轮测试发现的多条 Set-Cookie 被覆盖问题。
- mvn -pl ensure-proxy -am dependency:tree 成功。Reactor Netty 1.2.18、Netty 4.1.135.Final，代理无 Spring，engine 仅依赖 contracts，contracts 无依赖。
- 独立 JAR 使用外部配置转发本机重复查询参数，收到 HTTP 200 和 probe-ok。Ctrl+C 触发关闭钩子后，18080 和 19090 均未监听。缺失必要配置时启动退出码为 1。Windows 终端中文日志的 UTF-8 参数见 README。

## 01 工程初始化 · 2026-12-28（本机日期）

### 文件

- 追加已有 AGENTS.md 的协作规范，保留原文。
- 新增根目录 pom.xml、.gitignore、README.md、.mvn/central-settings.xml。
- 新增 docs/architecture.md、docs/roadmap.md、docs/decisions.md、docs/progress.md。
- 新增 ensure-contracts、ensure-engine、ensure-proxy、ensure-admin 各自的 pom.xml。
- 新增 ensure-contracts/src/main/java/com/ensure/contracts/package-info.java、ensure-engine/src/main/java/com/ensure/engine/package-info.java、ensure-proxy/src/main/java/com/ensure/proxy/package-info.java。
- 新增 ensure-admin/src/main/java/com/ensure/admin/AdminApplication.java 和 ensure-admin/src/test/java/com/ensure/admin/AdminApplicationTest.java。

### 已实现和已验证

建立四模块骨架和最小管理端。终端 java、javac 为 11.0.16.1，Maven 3.9.6 使用 G:\JDK21 的 21.0.1。未修改全局环境。Git 2.31.1.windows.1，目录尚未建库。

- 首次 mvn clean verify 在原有 HTTP 镜像超时，未进入测试。使用 README 中的 -gs 和缓存参数后，clean verify 和 dependency:tree 均 BUILD SUCCESS，父工程及四个模块成功。再次加 -o 离线执行 clean verify 通过。
- 实际依赖树确认 contracts 无依赖，engine 仅依赖 contracts，proxy 依赖 contracts 和 engine，admin 内部只依赖 contracts。Spring Boot Web 3.5.16 和测试用 JUnit 5.12.2 仅由 admin 引入。
- JUnit 启停测试 1 项通过，失败、错误、跳过均为 0。验证回环地址随机端口、未注册路径 HTTP 404 和上下文关闭。其余模块无业务代码、无测试。
- 独立 JAR 首次启动后本机管理管道被沙箱拦截，结束本次验证进程后重试。JDK 21 本地运行 JAR，临时启用 Spring 应用管理功能，127.0.0.1:59061 根路径返回 404。通过本机 JMX 请求关闭，日志出现 Graceful shutdown complete，进程退出码 0。临时验证程序和日志位于 target，已由再次构建清理。

### 遗留与下一步

默认 HTTP 镜像和默认 Java 11 未变，运行方式见 README。Spring Boot 3.5.x 维护状态见决策 07。未验证生产部署、性能或模型效果。下一阶段 02 仅计划用固定本地上游验证 HTTP 反向代理。
