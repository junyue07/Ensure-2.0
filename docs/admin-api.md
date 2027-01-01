# Ensure Console REST 契约（13D）

前缀 `/api/admin`，35 个 HTTP 方法与路径组合（含两组同义查询）。UTF-8 JSON。客户端使用同源请求、携带会话 Cookie，禁用缓存。不将凭据、令牌、配置详情或原始错误写入日志或本地持久化。服务器生成 `X-Request-Id`，与响应体对应。

```json
{"code":0,"message":"success","data":{"items":[],"total":0,"page":1,"pageSize":20},"requestId":"…"}
```

成功一般 HTTP 200，空返回为 `data:null`。提交成功为 HTTP 202、`code:0`、`message:"AWAITING_PROXY"`。失败 `code` 为 HTTP 状态整数，`message` 为机器可读错误名。时间为 Unix 毫秒，ID 中管理员和审计流水使用数字，版本为正整数，草稿、历史及发布 ID 使用 UUID 字符串。详情仅在经过验证的规则与脱敏文档上提供 `content`，站点信息不返回服务凭据、密钥、账号摘要和配置文件路径。

分页用 `?page=1&pageSize=20`，页码 1–100000，每页 1–100。服务端固定排序，拒绝 `sort`。用户按 ID、站点按站点标识升序，其他列表最近优先。分页返回如上，以下表格以「页」标注。

## AI 识别实验

`POST /lab/analyze` 要求 LAB_ANALYZE、登录会话及同源 CSRF 令牌。只接受 application/json，无查询参数。示例中的 version 需读自已生效的 MASKING_POLICIES 版本。

```json
{"site":"education","version":7,"route":"/api/research/projects","path":"/data/*/description","text":"星河计划已于上周向社会公开。","mode":"CONFIGURED","first":"PUBLIC","second":"PRIVATE"}
```

- 站点配置状态新增 labEnabled，表示管理端启用了实验通道。实际执行还要求站点开启 AI、在线回执为 APPLIED、版本和摘要一致且实例匹配。仅接受当前策略里的自由文本字段。mode 为 CONFIGURED、RULE_ONLY、MODEL_ONLY 或 HYBRID。条件取 PUBLIC、PRIVATE、MEMBER、DENIED、EXPORT。禁止附带身份属性和策略文档。
- 结果 data 含 site、version、mode、model（本次加载的部署清单 SHA-256，纯规则为 null）、offsets、status、rules、predictions、branches、elapsedMs。耗时为代理实验计算时间。实体区间是原始 Unicode 码点 [start,end)，不返回实体原文属性。PROJECT 的 project.state 和 project.scores 来自模型。分数未经校准。两组 branches 依次给出实际虚构条件、字段 action、reason、output 和 traces。以字段结果为准，实体轨迹含策略编号、动作、匹配原因 reason 和资格依据 basis。
- COMPLETE 仅说明已执行，不能保证无遗漏。EMPTY 正常保护隐藏，FALLBACK 表示区间或处理异常。仅规则模式不产生模型分数。未授权字段不进入该条件的策略执行，识别列表来自管理员主动提交的虚构实验输入。
- 400 非法结构或输入，401 会话无效，403 权限不足或 CSRF 错误，409 版本漂移，413 请求过大，422 未配置字段、分词超长、容量超限或识别不完整，429 单槽繁忙，503 未启用、离线或推理失败，504 超时。返回统一 requestId，不缓存，不自动重试。
- 外部客户监听器没有实验接口。独立回环通道仅接收实验请求，管理端不代理浏览器提交的 URL。管理审计仅记操作标识、站点、操作者、状态、时间及成功时的耗时与数量。实验正文、词元、分类明细及预览不落库。

## 运行统计

已登录读权限使用 `GET /api/admin/dashboard?siteId=education&range=15m`。省略 siteId 返回全部受管站点。range 支持 15m、1h、24h，默认 15m。非法范围返回 400 INVALID_RANGE，未知站点返回 404 NOT_FOUND。保留原 overview 不变。实际调用返回的 data 节选如下，trend 仅展示最后一项。

```json
{
  "range": "15m",
  "width": 60000,
  "start": 1798730640000,
  "cutoff": 1798731518175,
  "collectedAt": 1798731514112,
  "summary": {
    "requests": 46,
    "blocked": 6,
    "alerts": 11,
    "limited": 0,
    "banned": 0,
    "masked": 10,
    "partial": 25,
    "replaced": 35,
    "hidden": 15,
    "fallback": 5
  },
  "trend": [
    {
      "time": 1798731480000,
      "counts": {
        "requests": 0,
        "blocked": 0,
        "alerts": 0,
        "limited": 0,
        "banned": 0,
        "masked": 0,
        "partial": 0,
        "replaced": 0,
        "hidden": 0,
        "fallback": 0
      },
      "partial": false
    }
  ],
  "sites": [
    {
      "id": "education",
      "counts": {
        "requests": 46,
        "blocked": 6,
        "alerts": 11,
        "limited": 0,
        "banned": 0,
        "masked": 10,
        "partial": 25,
        "replaced": 35,
        "hidden": 15,
        "fallback": 5
      },
      "covered": 13,
      "first": 1798730661816,
      "last": 1798731514112,
      "state": "FRESH"
    }
  ]
}
```

- start、cutoff 是包含当前分钟的查询起点和查询时刻。width 为毫秒。collectedAt 是选中站点最近一次实际采集时间的最大值。站点 first、last 为区间内首末观测时间，无观测时间为 0。covered 为有数据的分钟数。FRESH 表示最近 15 秒内采集，STALE 已过期，MISSING 无数据，ERROR 读取异常。代理在线状态另查站点配置回执。
- trend 按时间升序返回 15、60 或 1440 个 UTC 分钟。partial 布尔值标明部分覆盖。缺测 counts 为 null，全部缺测时 summary 也为 null。零表示已观测且计数为零。站点、趋势及汇总取同一批分钟记录。
- requests 外部请求，blocked 规则阻断，alerts 告警放行，limited 限流，banned 封禁，masked 脱敏响应，fallback 异常保护。counts 中 partial 为部分遮蔽字段数，另有 replaced 替换、hidden 隐藏。三项之和是已处理字段总数。详见[统计说明](console.md)。

## 认证与授权

服务端会话 `ENSURE_CONSOLE`，HttpOnly、SameSite=Strict、Path=/api/admin，闲置 20 分钟过期。登录前 GET 获取 CSRF，将 `data.token` 放入 `data.header` 指定的请求头（`X-CSRF-TOKEN`）。所有写操作含登录、注销都需要它。登录成功轮换会话 ID 并清除旧令牌，须重新 GET。注销或改密后重新建立会话。登录和改密共用每分钟 20 次的进程级上限。

所有角色可读站点、配置和审计（SITE_READ、CONFIG_READ、AUDIT_READ）。AUDITOR 只能读和管理自身会话、密码。SECURITY_ADMIN 和 SUPER_ADMIN 另有 CONFIG_EDIT、CONFIG_PUBLISH、CONFIG_ROLLBACK、LAB_ANALYZE，范围为全部受管站点。只有 SUPER_ADMIN 具备 ADMIN_MANAGE。下表「读、编辑、发布、回滚、管理」对应上述权限，认证类接口另标。请求字段均为必填，未列出时无需正文。

|方法和路径|权限|请求 JSON 字段|data|
|---|---|---|---|
|GET /auth/csrf|匿名|—|header, token|
|POST /auth/login|匿名 + CSRF|username, password|user, permissions|
|GET /auth/me|登录|—|user, permissions|
|POST /auth/logout|登录|—|null|
|PUT /auth/password|登录|currentPassword, newPassword|null|
|GET /users|管理|—|用户页|
|POST /users|管理|username, displayName, role, password|null|
|PUT /users/{id}|管理|enabled 布尔值, role, version|null|

`user` 含 id、username、displayName、role、version。permissions 为字符串数组。用户页各行使用 display_name，另有 enabled、last_login_at。用户名 3–48 位，英文字母开头，其余可用英文字母、数字、下划线与连字符。显示名 1–80 字符，口令 14–128 字符。不能禁用或降级最后一个可用超级管理员。

## 站点、配置和审计

|方法和路径|权限|请求|data|
|---|---|---|---|
|POST /config/import|编辑|无路径参数|imported 新站点数|
|GET /sites|读|—|站点页|
|GET /sites/{site}|读|—|站点|
|GET /sites/{site}/configs|读|—|配置状态数组|
|GET /sites/{site}/status|读|—|同上|
|GET /sites/{site}/configs/{type}|读|—|单项配置状态|
|GET /overview|读|—|概览|
|GET /system/status|读|—|同上|
|GET /operations|读|可选查询 siteId|操作页|
|GET /publications|读|可选查询 siteId|发布页|
|GET /publications/{id}|读|—|发布记录|

- `site` 使用 site_id。站点含 id、site_id、name、enabled、domains、upstream、auth_mode（REMOTE / LOCAL / PASSTHROUGH）、ai、source（指纹）、routes、created_at、updated_at、version。domains、routes 是逗号分隔字符串。
- 配置状态含历史摘要、confirmed_version、matchesDisk、state（ONLINE / UNKNOWN）。可用时另有 diskSha256、diskVersion、updatedAt、receipt。来源异常可见 sourceError。receipt 包含 siteId、configType、instanceId、pid、startedAt、pathHash、loadedVersion、loadedSha256、lastAttemptVersion、lastAttemptSha256、result、attemptedAt、updatedAt、errorCode。没有新鲜回执时不要以 confirmed_version 展示在线。
- 概览含 startedAt、database、siteCount、configs（按站点标识映射到配置状态数组）、pending（未决数）、latest、failures（最近发布及失败各最多 5 条）。
- 操作含 id、admin_id、username、operation、object_id、site_id、result（HTTP 状态）、created_at、request_id、summary。匿名操作及未关联对象可为 null。
- 发布含 publish_id、site_id、config_type、revision_id、target_version、sha256、previous_version、operation（PUBLISH / ROLLBACK）、status、created_at、applied_at、error_code、actor、draft_id、instance_id。applied_at、error_code、draft_id、instance_id 可为空。

## 草稿及发布

|方法和路径|权限|请求|data|
|---|---|---|---|
|POST /sites/{site}/drafts|编辑|type|草稿详情|
|GET /sites/{site}/drafts|读|—|草稿摘要页|
|GET /drafts/{id}|读|—|草稿详情|
|PUT /drafts/{id}|编辑|version, content|草稿详情|
|DELETE /drafts/{id}?version=N|编辑|查询版本|null|
|POST /drafts/{id}/validate|编辑|version|草稿详情|
|GET /drafts/{id}/diff|读|—|base 历史摘要及 changes，按顶层字段映射到 [原值,新值]|
|POST /drafts/{id}/publish|发布|version, note|发布记录|
|GET /sites/{site}/revisions|读|—|历史摘要页|
|GET /revisions/{id}|读|—|历史详情|
|POST /revisions/{id}/rollback|回滚|version, note|发布记录|

- type 为 `SECURITY_RULES` 或 `MASKING_POLICIES`。草稿摘要含 draft_id、site_id、config_type、base_version、sha256、validated、actor、updated_at、version。详情增加 creator、created_at、content。content 为序列化后的 **JSON 字符串**，UTF-8 上限 256 KiB，内部 version 保持 base_version。
- 保存与校验都递增草稿 version。编辑后 validated 重置，显式校验通过后使用最新草稿 version 发布。note 为 1–160 字符非空说明。
- 历史摘要含 revision_id、site_id、config_type、version、sha256、source_version、created_at、actor、note、item_count。详情增加 content。回滚 URL 用目标历史 ID，请求 version 使用当前管理配置版本。回滚创建新版本。
- 提交后用 publish_id 轮询详情。PENDING 表示登记意图，WRITTEN 表示文件已写，UNCONFIRMED 表示尚不能确认，可继续查询。APPLIED 才是代理已加载，REJECTED 表示拒绝并恢复，FAILED 表示写入失败或中断。参见[恢复流程](config-publication.md)。

## 错误处理

|HTTP|常见 message 及措施|
|---|---|
|400|INVALID_REQUEST、PAGINATION、PASSWORD_POLICY、NOTE_REQUIRED、SOURCE_DENIED，检查输入|
|401|LOGIN_FAILED、UNAUTHENTICATED，重新获取 CSRF 和登录|
|403|FORBIDDEN、CSRF，核查权限和令牌|
|404 / 405 / 415|NOT_FOUND、METHOD、MEDIA_TYPE|
|409|CONFLICT、STALE_DRAFT、VERSION_MANAGED、PUBLICATION_OPEN、NO_CHANGE、LAST_SUPER_ADMIN、DISK_CHANGED、PROXY_DRIFT、NOT_RELOADABLE，刷新状态，禁止盲目重试|
|413 / 422|TOO_LARGE、INVALID_SOURCE、INVALID_CONFIG、VALIDATION_REQUIRED|
|429|LOGIN_LIMIT，等待窗口恢复|
|500 / 503|INTERNAL、DATABASE_UNAVAILABLE、WRITE_FAILED，最后一种可在 data 取得失败发布记录|

## 可执行示例

在已执行 Init、Start 的演示目录使用 PowerShell 7。普通独立部署将读取本地凭据的那行替换为 `$secret=Read-Host 'console' -AsSecureString`。首次部署在登录后调用导入。完整发布示例见 [admin_demo.py](../scripts/admin_demo.py) 的 Console 和 demonstrate。

```powershell
$api='http://127.0.0.1:18090/api/admin'
$secret=(Import-Clixml runtime/console-demo/clients.xml)['console']
$csrf=(Invoke-RestMethod "$api/auth/csrf" -SessionVariable web).data
$body=@{username='console';password=[Net.NetworkCredential]::new('',$secret).Password} | ConvertTo-Json
try {
  (Invoke-RestMethod "$api/auth/login" -Method Post -WebSession $web -Headers @{$csrf.header=$csrf.token} -ContentType 'application/json' -Body $body).data.user | Format-List
} finally { Remove-Variable body,secret }
$csrf=(Invoke-RestMethod "$api/auth/csrf" -WebSession $web).data
$headers=@{$csrf.header=$csrf.token}
(Invoke-RestMethod "$api/config/import" -Method Post -WebSession $web -Headers $headers).data | Format-List
(Invoke-RestMethod "$api/sites/education/status" -WebSession $web).data | Format-List config_type, version, confirmed_version, diskVersion, state
Invoke-RestMethod "$api/auth/logout" -Method Post -WebSession $web -Headers $headers
Remove-Variable headers,csrf,web
```

## 安全审计

下列三个 GET 均要求 AUDIT_READ。现有三个角色均有全站审计读权，无站点子集角色。列表与状态仅在 managed_site 内查询，详情同时匹配站点与请求 UUID。登录失效 401，缺少权限 403，不存在或站点错配 404，非法范围和参数 400。接口外层 requestId 是管理请求标识，业务追踪使用 items[].request_id 或 trace.id。

- /audit 支持可选 siteId、from、to（结束时间的 Unix 毫秒闭区间，默认一小时，最多 24 小时）、page（1–100000）、pageSize（1–100，默认 20）、id（完整 UUID）。view 选 all、protection（非 PASS）、blocked（规则阻断）、masked（实际交付并改变字段）、fallback。可叠加 waf=PASS/ALERT/BLOCK/LIMITED/BANNED、action、entity、cause。后三者是请求内分类集合独立匹配，不保证来自同一字段。按结束时间和 UUID 降序，返回 items、total、page、pageSize、from、to、fields、blocked、masked、fallbacks。列表不带字段事件。
- /audit/{site}/{id} 返回 trace 与 publications，按实际规则和脱敏版本关联本站 APPLIED 发布。初始配置可能没有发布记录。上下文和字段定义见[审计说明](audit.md)。
- /audit/status 可指定 siteId。按站点返回 last（最近采集轮次成功时间）、heartbeat（分段状态更新时间）、pending（待导入段）、recovered（迟到补采请求）、dropped、failures、expired、gaps、invalid、truncated 和 error。未完成首次采集时可能为空。

实验 analyze 成功时增加 experimentId、adminMs、waitMs、queueMs、proxyMs、overheadMs、modelMs（仅规则为 -1）。受控失败仍用统一错误封装，已观测时间可能在 data 中，observedMs 不代表模型完成。PROXY_TIMEOUT 指代理执行截止，TIMEOUT 指推理路径返回超时，CONNECT_TIMEOUT 指内网连接超时，ADMIN_TIMEOUT 指管理端等待超时、代理结果未确认。均不自动重试。
