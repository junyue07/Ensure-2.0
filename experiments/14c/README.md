# 14C · HTTPS 客户端交付对照

在 6a210ce 基线上执行[计划 v1](PLAN.md)。计划清单 SHA-256 为 `e54758a06a30ffe81a71034cf2829e659bc02acc0a7f41e671474d4f9101b5a0`。14B 已知结果，同一批合成材料用于构造场景对照，不能当作又一次独立盲测。

## 首轮实测

JDK 21 正式代理和 education-server。客户端校验站点 CA、SNI 和域名，代理分别校验 HTTPS 回源和内部授权端证书。隔离账户同一会话每页四条。两组经 TLS 1.3 串行请求各 15 页，全部 HTTP 200。逐页直接核对授权客户原文，120 次文本观察均与封存输入一致。授权服务 30 次批量查询全部成功。13D 以请求 ID、站点、字段模板及返回序号映射资源 ID，120 个字段均核实权限和版本。未运行管理端采集。

|业务条件|应保护|选择性全遮|部分可见|完整可见|正常整段隐藏|异常整段隐藏|未交付或不确定|有可见项目的文本|
|---|---:|---:|---:|---:|---:|---:|---:|---:|
|A 未确认公开|56|0|0|0|56|0|0|0/40|
|B 允许公开|43|0|0|0|43|0|0|0/34|

|业务条件|应保留|完整保留|部分保留|选择性遮蔽|正常整段隐藏|异常整段隐藏|未交付或不确定|
|---|---:|---:|---:|---:|---:|---:|---:|
|A 未确认公开|0|不适用|0|0|0|0|0|
|B 允许公开|13|0/13|0|0|13|0|0|

每组 51 个字段有检出并触发 STRICT，9 个未检出触发 EMPTY。无目标及仅含人名或机构的两组各 10 篇均不可读。每组 2089 个非实体码点随字段隐藏。13D 明细中每组 84 次 NER 来源、零次规则补充。实体类型与状态序列逐篇符合 14B 离线结果，审计无区间，不能证明在线边界精度。14B 人工边界 G 的误判公开 3/43 和公开召回 6/13 不代表 HTTPS 效果。

P002 业务成员关系按否、是、否变化，三次均为 STRICT 隐藏。无权角色收到 403，正常无检出与独立 1 ms 故障进程的模型超时均收到 200 和隐藏标记，只有后者属于异常回退。主实验始终为 1000 ms。隔离库初始化首次遇到 H2 只读，解决本机写入权限后用样本外数据验证。未重复正式请求。恢复后 H2 原有演示记录 12 条、临时记录 0 条，原成员关系和学生角色已核对，两个服务端口无监听。

## 本机只读操作

在项目根目录使用 PowerShell 7。需保有原封存、14B 本机产物、14C 取证和冻结版本，不能从公开仓库还原私人输入。

```powershell
$py = '.\ml\.venv\Scripts\python.exe'
& $py -B -X utf8 -m unittest discover -s experiments/14c
& $py -B -X utf8 experiments/14c/report.py replay
Get-Content -Encoding utf8 runtime/14c/results/report.md
```

重放核对封存、运行清单、审计分段与观察摘要，用逐码点独立计数重新验证各组，逐字节检查报告、JSON、CSV 和匿名明细。不启动模型或服务。14A 检查器内部打印的“尚未封存”只针对原始准备条件，最终以 14B 验证结果为准。

## 从全新隔离目录复现实验

仅用于有授权且具备完整冻结材料的新工作副本。已存在首轮的目录不得清理或覆盖。保留本机 JDK 21、离线 Maven 仓库、DJL CPU 缓存，端口 29443、29493 空闲。以下按本机布局执行，命令失败即停。编译新 JAR 时打包时间可能影响摘要。请勿把新构建混入原运行清单。

```powershell
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
if (Test-Path runtime/14c) { throw '已有记录，请使用只读复算' }
$env:JAVA_HOME = 'G:\JDK21'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
$opts = @('-o','-gs',"$PWD/.mvn/central-settings.xml",'-Dmaven.repo.local=G:/MAVEN_REPOSITORY','-B','-ntp')
mvn @opts -f examples/education-server/pom.xml clean verify
mvn @opts -Pai -pl ensure-proxy -am clean verify
$py = '.\ml\.venv\Scripts\python.exe'
& $py -B -X utf8 -m unittest discover -s experiments/14c
& $py -B -X utf8 experiments/14c/plan.py
& $py -B -X utf8 experiments/14c/lab.py
& $py -B -X utf8 experiments/14c/exercise.py seed
& $py -B -X utf8 experiments/14c/exercise.py controls
& $py -B -X utf8 experiments/14c/exercise.py run
& $py -B -X utf8 experiments/14c/report.py publish
& $py -B -X utf8 experiments/14c/report.py replay
```

只在本机 runtime/14c/lab 生成临时身份、私有 CA 和 H2。Fixture 使用正式服务自带驱动，在无请求且连接池释放文件时独占写入。业务侧只接收资源号、正文和场景属性。仅在隔离副本显式选用 STRICT，原站 ENTITY_ONLY 保持不变。取证保留状态与码点位图，不写交互正文。计划、预期、分段、临时机密和明细均受 runtime 忽略规则保护。
