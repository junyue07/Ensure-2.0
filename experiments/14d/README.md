# 14D · 自由文本隐藏原因与单变量 HTTPS 对照

## 最早的决定性差异

14C 在生成隔离配置时就改变了自由文本模式。见 [plan.py 的 strict](../14c/plan.py) 和 [lab.py 的 init](../14c/lab.py)。下表区分留存事实和原样例的新复现。d9fdfb8 到 5a6e8d9 的代理、引擎、配置、业务示例和演示脚本没有源码差异。

|检查项|13D 教务站|14C 隔离基线|
|---|---|---|
|启动路径|管理演示双站，HTTPS|单站，HTTPS|
|P002 访问|4 条升序中第 2 条|单条分页第 2 页|
|站点和路由|education · GET /api/research/projects|相同|
|资源与候选|projectId → PROJECT 记录，/data/*/description 为自由文本|相同|
|身份和场景|REMOTE、普通学生、VIEW、education.read 与 project.read|相同|
|实际历史请求规则和字段策略版本|15 / 7|17 / 7|
|识别源 / 未匹配动作|HYBRID / HIDE|相同|
|自由文本模式|ENTITY_ONLY|STRICT|
|字段策略文件 SHA-256|7d2d49b6ade842c322a0ea7e4b737c4b36d841a46a8f6fc2987012047596b31e|36a2d31d0ff6a4b9583510e5230eeb9e84d04a0278523b86a3123a87fea47893|

以 13D 请求 ID 查原 13D 分段，记录的项目状态均为 UNDISCLOSED，动作依次为 REPLACE、KEEP、REPLACE。原脚本检查 P002 及相应名称或占位符。14C 的三个 P002 记录均通过直接回源逐码点核对，客户端等于隐藏标记且原因 STRICT。两者均引用同一版 DemoData 固定正文。历史审计没有原文、响应字节或当时策略文件哈希，无法仅凭旧审计证明每个字节完全相同。表中哈希来自 14A 锁定的实际站点文件与 14C 保存的副本，解析后唯一差异为 freeTextMode。保留的 13D 配置属于专门的选择性演示。没有用版本号代替内容校验。

## 代码路径

1. [CatalogApi.grants](../../examples/education-server/src/main/java/example/education/CatalogApi.java) 按 ID 查成员和公开属性。普通用户可看目录，成员或业务已公开时才有明文资格。[RemoteGrants](../../ensure-proxy/src/main/java/com/ensure/proxy/auth/RemoteGrants.java) 校验身份绑定、资源集合和权限，按 ID 建表后按当前行映射，明文资格不等于保留动作。
2. [PolicyBasedFieldProcessor.process](../../ensure-engine/src/main/java/com/ensure/engine/masking/PolicyBasedFieldProcessor.java#L140) 检查授权后提交模型。finish 进入 [processField](../../ensure-engine/src/main/java/com/ensure/engine/masking/PolicyBasedFieldProcessor.java#L236)，先要求检测完成并验证区间。未声明结构化类型且为 STRICT 时直接返回 HIDE，早于逐实体策略计算。识别执行成功不证明覆盖完整。无检出时 reason 优先给 EMPTY。FieldResults 将 HIDE 渲染成固定隐藏标记。
3. ENTITY_ONLY 仍隐藏空结果。非空时 [MaskingPolicyEngine.decide](../../ensure-engine/src/main/java/com/ensure/engine/masking/MaskingPolicyEngine.java) 按权限、等级及优先级判断，显式隐藏优先，未匹配或冲突隐藏。成员策略 member-project、公开策略 public-view、普通替换 view-project 均沿用原条目。模型只能收紧公开资格。多项目无法绑定逐提及授权时，AMBIGUOUS_PROJECT 会将 KEEP 收紧为 HIDE，任一 HIDE 覆盖整字段。导出、分享和异常路径未变。
4. [14C 取证](../14c/delivery.py) 先核对 HTTP、资源和字段。仅完整隐藏标记计为整隐。缺失、null、错误状态、未知 ID、解析失败不算隐藏。项目占位符按替换处理。测试未发现需要修改业务逻辑或原评分器的缺陷。

## 固定样例

新实验沿用两个正式 JAR、独立 CA 和回环 TLS，分别复用 managed 双站和 one 单站路径。未启动管理界面或重新发布旧规则。双站和单站均用当前冻结规则 17。两个策略版本均为 7。实际部署模型 11A.1、推理预算 1000 ms。保持同一个客户会话，代理重启加载固定快照。单站仅切换策略文件，其他站点文件摘要均相同。

|启动环境|P002 成员否、是、否|P001 业务公开关、开、关|会议通知|无权限|
|---|---|---|---|---|
|13D 双站选择性|替换、保留、替换|替换、保留、替换|EMPTY 隐藏|403|
|14C 单站严格|隐藏、隐藏、隐藏|隐藏、隐藏、隐藏|EMPTY 隐藏|403|
|同单站选择性|替换、保留、替换|替换、保留、替换|EMPTY 隐藏|403|
|同单站恢复严格|隐藏、隐藏、隐藏|隐藏、隐藏、隐藏|EMPTY 隐藏|403|

四轮共 56 请求。每轮有 13 个模型批次、31 个字段、1 个空检测，另有 1 个客户拒绝。每次新复现均直接核对上游，P002 单条及正反序数组中第 2、第 4 位一致。P001、P002 单条均检测一个项目。独立授权核对显示记录始终可看，明文资格均按否、是、否变化，代理审计核对成员及公开位。额外授权查询仅作交叉验证，不能当成原始授权报文。超时沿用 14C 单独故障进程真实记录，HTTP 200、MODEL_TIMEOUT、异常整隐。本轮未改预算或人为再触发超时。

## 同批 60 篇事后对照

A 未获业务公开资格，B 允许公开。严格组直接取已复算的 14C 首轮。选择性组沿用同一预期表和正式 JAR，15 页 × 4 条 × 两组，串行首轮，无重试。实际 30 次 HTTPS 均为 200，30 个授权批次与模型批次成功，120 个字段审计匹配。开始前锁定摘要 e202f690382381871ea0b39d2d6109b094812a3ef25259259d7e7a0353af3d1c。

|模式与条件|应保护提及|选择性全遮|部分可见|完全可见|正常整隐提及|异常整隐|未交付|不确定|应保留完整保留|
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
|严格 A|56|0|0|0|56|0|0|0|不适用|
|严格 B|43|0|0|0|43|0|0|0|0/13|
|选择性 A|56|50|5|0|1|0|0|0|不适用|
|选择性 B|43|35|3|2|3|0|0|0|2/13|

选择性 B 的 13 次应保留中另有 2 次部分保留、5 次完全遮蔽、4 次整隐。两个应保护却完整可见的单项目，审计均为业务允许、DISCLOSED、PUBLIC_ALLOWED、KEEP。离线严格定位命中但状态错误。不能从没有区间的在线审计单独证明边界相同。

|模式与条件|整隐字段|无目标原文|非实体码点保留|相对严格转可读|其中有保护残留|
|---|---:|---:|---:|---:|---:|
|严格 A、B 各组|60/60|0/10|0/2089|基线|不适用|
|选择性 A|9/60|0/10|1742/2089|51/60|5/51|
|选择性 B|12/60|0/10|1648/2089|48/60|5/48|

转可读指整隐转为原文或局部处理后的正文。每组无目标有 8 篇空检隐藏、2 篇改写。选择性 B 的 12 篇整隐含 9 篇空检及 3 篇双项目授权歧义。同一字段可同时影响应保留和应保护提及。非实体保留按原文码点和实际交付对齐，本次未见多解。结果限于这一组合成材料，不能外推生产风险。

## 本机复算

PowerShell 7，在项目根目录执行。首轮审计与匿名请求表仅留本机。evidence.csv 按请求 ID、资源 ID 和槽位列出模式、权限、推理证据、动作、原因和客户端结果。明文资格未单独查询时标记未记录。

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
& $py -B -X utf8 experiments/14c/report.py replay
& $py -B -X utf8 experiments/14d/review.py replay
& $py -B -X utf8 -m unittest discover -s experiments/14c
& $py -B -X utf8 -m unittest discover -s experiments/14d
```

仅限有冻结输入、原 JAR 与 DJL 缓存的全新隔离工作副本。需 JDK 21。按顺序执行 freeze.py、station.py、controls.py，在核对固定样例后显式执行 measure.py --isolated-entity-only，最后 review.py publish。已有运行目录请用只读复算。不得清理旧记录后择优。使用末尾恢复与进程归属检查，异常退出后需核实隔离库和站点状态。
