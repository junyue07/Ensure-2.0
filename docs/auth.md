# 11D 本机登录与逐记录授权

## 一键对照

使用 Windows、JDK 21、Maven 和 [11C 的本地模型与分词缓存](ai-inference.md)。从项目根目录启动，构建一次后只需运行最后一条命令。

```powershell
mvn -Pai -pl ensure-proxy -am clean package
.\scripts\auth-demo.ps1
```

脚本通过标准输入把五个独立的随机口令交给本地初始化工具。临时账户仅保存加盐派生结果，文件名随机，正常退出时删除。脚本启动回环模拟上游 19092 和代理 18082，验证未登录请求，再分别登录、查询身份、比较项目、学生、导出和分享，逐个注销并复查 401。最后关闭两个服务，扫描进程日志，不打印令牌。不要将包含虚构原文的上游端口对外开放。

## 保留本地账户并手动操作

```powershell
.\scripts\auth-demo.ps1 Init
.\scripts\auth-demo.ps1 Start
```

Init 只需一次，在交互终端依次为五人输入 12 至 128 个字符的虚构口令。已有文件会拒绝覆盖。Start 保持当前窗口运行，在另一个窗口执行 `.\scripts\auth-demo.ps1 Compare` 逐个输入，或只验证一人。

```powershell
$base = 'http://127.0.0.1:18082'
$credential = Get-Credential -UserName member01 -Message '请输入本机演示口令'
$body = @{ username = $credential.UserName; password = $credential.GetNetworkCredential().Password } | ConvertTo-Json
$session = Invoke-RestMethod "$base/auth/login" -Method Post -ContentType 'application/json' -Body ([Text.Encoding]::UTF8.GetBytes($body))
$headers = @{Authorization = "Bearer $($session.accessToken)"}
try {
    Invoke-RestMethod "$base/auth/me" -Headers $headers
    (Invoke-RestMethod "$base/api/research/projects" -Headers $headers).data
    (Invoke-RestMethod "$base/api/student" -Headers $headers).data
} finally {
    Invoke-RestMethod "$base/auth/logout" -Method Post -Headers $headers
    Remove-Variable session,headers,credential,body
}
```

启动窗口输入 `r` 重载账户，输入 `q` 关闭。修改本地文件后必须重载或重启才生效。无效文件不会替换旧配置。禁用、删除、同名换人或改密会撤销已有会话，重新启用后须重新登录。角色变更在下一次会话校验时生效。在途请求保持该次已确认的身份。角色权限映射、项目属性和路由在启动时加载，修改后需重启。

## 配置、边界和失败行为

- 未指定 `auth.path` 时不加载账户、不注册认证过滤器。使用[独立示例](../config/proxy-auth.example.properties)才启用本机认证。路径都以进程工作目录为基准。演示只监听 127.0.0.1。非本机部署必须先提供 TLS 保护、限制上游直连并接入可信身份及业务数据源。
- [账户模板](../config/accounts.example.json)只有 users 数组，每项提供 userId、username、enabled 和 roles。初始化为每项增加 passwordHash，保存 algorithm、iterations、salt、derived。PBKDF2WithHmacSHA256 每账户独立 16 字节随机盐、600000 次迭代、32 字节派生值。盐和派生值以 Base64 表示。使用 MessageDigest.isEqual 校验。实际文件 `config/local/accounts.json` 不入库，请限制本地文件访问权限。
- [认证目录](../config/auth.example.json)配置 accountsPath、sessionSeconds、maxSessions、loginsPerMinute、角色权限、保护路由的资源类型和场景、按项目 ID 索引的 published 及 members 用户 ID 集合。学生信息与项目描述分别使用固定指针和数组指针。认证与响应保护路由必须一致。未知或重复账户、未定义角色、悬空成员引用拒绝加载。模板、配置和账户文件使用 UTF-8，单文件上限 256 KiB。
- 登录只接受 POST 和 UTF-8 JSON 的 username、password 两个字符串。本地认证接口最多 2048 字节，me 只允许 GET，logout 只允许 POST，两者都要求空正文。登录失败统一 401。按连接 IP 使用 60 秒滑动窗口，示例每分钟 20 次、最多 1024 个键，专用密码计算调度器 2 线程、每线程最多排队 4 次。限流或过载返回 429，会话满返回 503。登录结果禁止缓存。
- 每次登录签发 32 字节随机值的无填充 Base64URL 令牌。服务端仅按 SHA-256 摘要查询会话，存储账户引用和单调签发时间。示例 256 个会话，固定 1800 秒有效，每次校验检查有效期并重取账户，每 30 秒清理，注销立即删除。仅限单机，重启即失效。
- 只接受一个 Authorization Bearer 头。查询串传凭证或认证接口带查询串返回 400。缺失、格式错误、重复或冲突的头返回 401。无路由权限返回 403。认证开启时保留 /auth/ 与 /api/ 命名空间，未配置路径拒绝转发。仅使用规范路径。网关移除 Authorization，受保护请求还移除 Cookie 及自报身份头。仅固定上游响应中的项目 ID 用于查可信资源，不以名称、模型判断、参数或数组位置授权。缺失、重复、未知 ID 整批拒绝，授权事件与字段审计通过网关 requestId 关联，不记录口令、令牌、身份明细或正文。
- [演示策略](../config/masking-auth.example.json)显式使用 ENTITY_ONLY，原有 STRICT 默认值不变。模型可能误判或漏检，演示只使用虚构单项目记录。多项目字段不能共享单项目资格。空实体、模型异常和超时仍隐藏。单机内存会话和本地 JSON 只用于本机验证。

## 同一业务接口实测

五个账户都调用 GET `/api/research/projects`，在相同上游数据上执行实际 ONNX 和策略处理。下表列出保留原名的记录，其余名称替换为 `[科研项目]`。

| 账户 | 原名可见的记录 | 学号和邮箱 | 导出和分享 |
|---|---|---|---|
| student01、teacher01 | P001 星河计划 | 部分展示 | 403 |
| member01 | P001、P002 云帆工程 | 部分展示 | 403 |
| member02 | P001、P003 远舟工程 | 部分展示 | 403 |
| admin01 | P001、P002、P003、P004 晨曦计划 | 完整展示 | 描述全部隐藏 |

P001 由业务确认公开。P002 和 P003 的成员授权只在 VIEW 有效。教师虽有 project.read，仍需项目成员关系。导出与分享分别检查 project.export、project.share，获得路由访问权后仍执行严格隐藏策略。

## 回归入口

```powershell
mvn clean verify
mvn "-Pai,models" clean verify
mvn -pl ensure-proxy -am dependency:tree "-Dscope=runtime"
mvn -Pai -pl ensure-proxy -am dependency:tree "-Dscope=runtime"
```

默认测试使用临时账户和可控模型。models 额外运行冻结模型 HTTP 对照和原有跨语言一致性测试，需要相应本地资源。
