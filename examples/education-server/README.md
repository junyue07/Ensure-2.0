# 独立教育科研业务示例

## 可选客户授权目录

启用 `--education.catalog=true` 时需提供本地服务密钥。沿用原登录、注销和 SCHOOL 会话，每次重新查启用状态、账户版本与角色。禁用会提升版本，重新启用后必须重新登录。此模式关闭原来的纯服务凭据批量读取接口。

- GET /api/catalog/projects 只投影 catalog_visible 的项目 ID 与描述。目录仅向同时具备客户会话和服务凭据的请求开放。学生、教师、成员和管理员拥有经保护的目录阅读资格，不改变项目详情访问要求。
- GET /api/catalog/students 限学生本人、教师及管理员。POST /internal/security/authorize 二次检查会话与服务凭据，按稳定 ID 批量查询可见性及成员属性。GET /internal/security/counts 还要求管理员权限，只返回调用与批查询计数。
- [本机演示脚本](../../docs/remote-authorization.md)使用独立 local/catalog 库。只有显式开启 education.demo-controls 且匹配该库时才提供内部固定操作。POST /internal/demo 下的操作要求服务凭据、管理员会话及 X-CSRF，禁止在其他环境启用。原库新增的 catalog_visible 默认关闭，只有演示库首次填充的虚构项目主动开启。

这里是独立 Maven 工程。JDK 21、Spring Boot MVC、Spring JDBC、H2 文件库。只使用虚构数据。工作目录固定为本目录，默认监听 `127.0.0.1:19093`。

```powershell
mvn clean verify
# 只在首次独立使用时执行，按提示为五个账户分别输入口令
java -jar target/education-server.jar --init-accounts
java -jar target/education-server.jar
```

如果已经用仓库根目录演示脚本完成 Init，请跳过交互初始化。两种初始化方式不能混用。初始化不会覆盖已有账户文件。使用 Ctrl+C 关闭。首次启动自动建表并在事务中填充数据，后续以安装标识为准。H2 Console 关闭。仅在需要清空示例数据时执行一次 `java -jar target/education-server.jar --education.rebuild=true`，下次正常启动时去掉选项。重建检查库地址和安装标识，按外键顺序重填示例表，不删除文件。不要将数据库地址改为已有业务库。

## 业务接口

- `GET /health` 返回安装标识和当前进程处理的 API 请求数。健康查询本身不计数。
- `POST /api/auth/login` 接收 JSON 字段 username、password。服务端验证 PBKDF2-HMAC-SHA256 派生值（每账号随机 16 字节盐、60 万次、32 字节结果）。登录轮换会话，返回 data.user、data.csrf。后续携带 SCHOOL Cookie。空闲超时默认 1800 秒。
- `GET /api/auth/me` 读取当前身份。注销需向 `POST /api/auth/logout` 发送登录返回的 X-CSRF 值并携带会话。登录只接受 JSON，同源浏览器检查与 SameSite=Strict 配合。业务查询均只读。
- `GET /api/students`、`/api/students/{id}`、`/api/students/search?keyword=林`。student01 仅能访问自己的记录。teacher01、admin01 可查询全部，项目成员无学生目录权限。
- `GET /api/research/projects`、`/api/research/projects/{id}`、`/api/research/projects/search?keyword=星河`。可查看已公开和本人参与的项目，管理员可看全部。项目列表仅含 projectId 与 description。详情另有名称和负责人等字段。`/api/research/projects/{id}/members` 只允许对应成员或管理员访问。member01 属于 P002，member02 属于 P003。
- `GET /api/notices?keyword=中文` 对通知标题做参数化字面检索。列表页码 page 从 1 到 1000，size 从 1 到 8，默认每页 4 条。项目支持 order=asc 或 desc。响应含 code、message、data。代码中的样例手机号仅用作格式测试，禁止联系。

可选的两个内部数据源 `GET /api/internal/students` 和 `GET /api/internal/projects` 默认关闭。显式设置 `--education.internal-key=local/service.key` 时仅允许 IPv4 回环、单个有效 X-Upstream-Key、无终端 Cookie 和 Authorization 的只读请求。密钥文件须为独立随机 32 字节的无填充 Base64URL 编码。仅对本机受信任的服务进程开放。这两个接口具有批量读取原始数据的权限，禁止分发密钥给普通用户。

示例 HTTP 仅供受控本机。文件库和密钥目录需由操作系统限制访问。生产需隔离服务端网络、启用 TLS 和 Secure Cookie、限制登录尝试、管理密钥生命周期及撤权。不要将示例直接暴露到公网。
