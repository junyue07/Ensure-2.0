# Ensure Console 操作手册

管理端为独立 Spring Boot 进程，默认仅开放 `http://127.0.0.1:18090/api/admin`。本阶段提供 [REST API](admin-api.md) 和命令行演示。管理账户仅管理站点配置，无权代替客户登录或读取客户记录。代理停止或未接入回执时仍可登录，在线状态以[发布核对](config-publication.md)为准。

## 13B 管理界面

按[控制台文档](console.md)先构建后端再执行 BuildUI。以下旧命令中的 Build 和无参数 All 保留纯后端构建方式，会重新打包不含页面的管理 JAR。客户端和服务端同源，前端路由使用 URL 哈希。账号只能由管理员创建。新增 site_minute 表独立保存有限统计维度。

## 本机双站演示

Windows、PowerShell 7.2+、JDK 21、Maven、Python 3、已就绪的本地模型及 DJL 缓存。参见[多站点准备](multisite.md)。先关闭使用 18084、18443、19093、19094、18090 的演示。不要并行启动第二个 AI 代理。在仓库根目录运行。

```powershell
.\scripts\admin-demo.ps1 Build
.\scripts\admin-demo.ps1 Init
.\scripts\admin-demo.ps1 Start
.\scripts\admin-demo.ps1 Login
.\scripts\admin-demo.ps1 Sites
.\scripts\admin-demo.ps1 PublishDemo
.\scripts\admin-demo.ps1 MaskingDemo
.\scripts\admin-demo.ps1 StopAdmin
.\scripts\admin-demo.ps1 Start
.\scripts\admin-demo.ps1 Stop
.\scripts\admin-demo.ps1 Verify
```

不带参数执行 `.\scripts\admin-demo.ps1` 会构建、初始化、启动、查询并展示两次发布及回滚，完成后保留服务。可从同一 Windows 用户的其他终端执行 Stop。Init 仅在首次创建随机口令及两套客户数据，导入使用独立管理库。Start 复用已启动的进程，StopAdmin 后执行 Start 只补启管理端。Login 仅展示当前管理员和权限，其他动作独立登录。Sites 按顺序打印站点、类型、管理版本、磁盘版本、代理加载版本和状态。

演示在 `runtime/console-demo` 下保存当前用户 DPAPI 保护的客户端凭据、两套客户库、管理库、证书、配置和状态。Verify 单独使用 `runtime/console-verify`，含受控故障，结束关闭验收进程。版本号随重复执行递增。不要复制演示凭据到生产系统或把上述目录交给其他用户。脚本依靠进程创建时间、PID 和专用停止文件管理生命周期。遇到目录异常或端口已占用时先核查归属。

## 独立启动正式 JAR

可直接对已有 12C 配置启动。在仓库根目录准备已有的客户进程、`config/local/multisite/sites.json` 及其引用的有效文件，确保各站规则、策略路径独占，允许热更新。客户证书及私有文件准备见[多站点文档](multisite.md)。以下命令使用该目录的真实文件，发布会改变它们，如只做实验请用上面的隔离演示。各终端工作目录一致。

```powershell
# 代理终端，使用已构建的 AI 包与已有客户服务
$env:DJL_OFFLINE='true'
$env:RUST_FLAVOR='cpu'
$env:DJL_CACHE_DIR=(Resolve-Path ml/runs/onnx-11c/djl).Path
java "-Densure.status=runtime/status/sites" -jar ensure-proxy/target/ensure-proxy-2.0.0-SNAPSHOT.jar --sites config/local/multisite/sites.json

# 管理终端，空库首次启动前准备一次性口令文件
java -jar ensure-admin/target/ensure-admin-2.0.0-SNAPSHOT.jar --ensure.root=config --ensure.sources=config/local/multisite/sites.json --ensure.status=runtime/status/sites --ensure.bootstrap=runtime/admin/bootstrap.pass
```

在仅管理服务账号可读写的目录放置 `bootstrap.pass`，使用密码管理器生成单行 14–128 字符随机口令，UTF-8 无 BOM。空库初始化创建 `console` 超级管理员并删除一次性文件。没有内置密码，已有账户时跳过初始化，后续省略 bootstrap 参数。成功登录后执行 `POST /config/import`。不要通过命令行传入口令。独立启动的进程各自用 Ctrl+C 关闭。

管理端默认不配置任何导入来源。`ensure.sources` 接受逗号分隔的本地清单或单站 properties 文件，单站标识 `single`。文件路径相对进程工作目录，`ensure.root` 限制可管理范围，API 不接受路径。代理与管理端应使用一致的配置路径和回执根目录。仅管理端可写策略目录，仅代理可写回执目录，双方按需读取。限制本机账号、备份及日志访问。当前回执依赖可信文件权限和同机进程可见性，管理端 HTTP 只供回环使用，禁止直接暴露公网。

## 管理数据

Spring JDBC 初始化 `runtime/admin/database/console.mv.db`，脚本覆盖为演示目录下的 `database/console.mv.db`。H2 控制台关闭。`schema_version` 记录结构版本，`admin_user` 保存账号和随机盐 PBKDF2-HMAC-SHA256 摘要（60 万次），`managed_site` 保存站点摘要，`config_head` 关联管理版本和最近确认版本，`config_draft` 支持并发编辑检测，`config_revision` 仅追加历史，`publish_record` 记录发布结果，`admin_operation_log` 记录管理访问及拒绝状态。业务用户、会话、服务密码、私钥和模型均不导入。不要把秘密写进规则、说明或发布备注。用户禁用、改密及变更角色后，旧会话下次请求失效。

单机文件库只允许一个管理写进程。停机备份时保留管理库、受管目录和回执的对应关系。恢复后先核对三方摘要，遇到漂移暂停发布。管理端停机不影响两个客户系统及代理的当前快照。
