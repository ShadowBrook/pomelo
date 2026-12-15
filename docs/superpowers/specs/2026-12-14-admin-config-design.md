# 管理端动态配置（AI Token 与 OSS 服务地址）设计文档

> 日期：2026-12-14  
> 适用仓库：`pomelo`（后端 `pomelo-logic-server` / `pomelo-ai`）与 `pomelo-web`（前端管理页）

## 1. 背景与目标

当前 Pomelo 的 AI（`ai.*`、`stream.botUserIds`）与 OSS 对象存储（`media.*`）配置均在进程启动时从 `conf/config.yaml` / 环境变量读取并固化在单例中。随着后续需要将 OSS（MinIO/Silo）从单机拆分到独立服务器，并需要在运行期更换 AI Token / 模型，需要一套管理端能力：

1. **后端 Admin API（`pomelo-logic-server`）**：受管理员白名单保护，支持查看（密钥脱敏）、测试 OSS 连通性、更新并持久化 AI 与 OSS 配置。
2. **PostgreSQL 持久化 + 内存热更新**：配置写入 `im_system_config` 表，重启不丢失；通过 Vert.x EventBus `publish` 广播到同节点各 Verticle 及集群内其他 `logic-server` 节点实现秒级热更新，无需重启服务。
3. **前端管理页（`pomelo-web`）**：在主界面为管理员提供 `/admin` 入口，分组管理 AI 配置与 OSS 内/外网地址配置，支持修改前先探测 OSS 连通性。

---

## 2. 总体架构

```text
pomelo-web (/admin)
   │  Authorization: Bearer <JWT>
   ▼
ApiVerticle (/api/admin/config/*)
   ├─ 校验 JWT + admin.userIds 白名单（非管理员 403）
   ├─ 写入 PostgreSQL: im_system_config
   ├─ vertx.eventBus().publish("admin.config.reloaded", { scope: "ai" | "oss" })
   │     ├─▶ ApiVerticle 本地热替换 MinioObjectPresigner
   │     └─▶ LogicVerticle（本节点及集群其他节点）热替换 MinioObjectPresigner / AiConfig
   └─ pomelo-ai（独立 TCP 进程，非 Vert.x 集群成员）
         └─ 启动时及定时拉取最新 AI 运行时配置（bot 凭证鉴权）
```

### 为什么使用 EventBus 广播
* `pomelo-logic-server` 在单机模式下使用进程内 EventBus，在集群模式下已接入 `vertx-redis-clustermanager`，`vertx.eventBus().publish(...)` 天然具备跨 Verticle 与跨 `logic-server` 节点的广播能力，无需额外维护一套独立的 Redis Pub/Sub 监听逻辑。
* `pomelo-ai` 是独立的外部 TCP 客户端进程（不加入 Vert.x 集群），由服务端提供轻量运行时配置接口（使用 bot 账号登录后的 JWT 或内部 token 鉴权），`pomelo-ai` 启动时及周期性刷新即可感知 AI Token/模型变更。

---

## 3. 数据库设计与配置优先级

### 3.1 PostgreSQL 表结构（`db/schema.sql`）

```sql
CREATE TABLE IF NOT EXISTS im_system_config (
    config_key   VARCHAR(128) PRIMARY KEY,
    config_value TEXT         NOT NULL,
    updated_at   TIMESTAMPTZ  NOT NULL DEFAULT NOW(),
    updated_by   BIGINT
);
```

### 3.2 生效优先级与回落规则

1. **运行时生效顺序**：`im_system_config`（DB 动态配置） > `ConfigHolder`（`conf/config.yaml` 与 `POMELO_*` 环境变量）。
2. **启动加载**：`ApiVerticle` 与 `LogicVerticle` 启动连库后先从 `im_system_config` 读取已配置项，构造/刷新 `ReloadableMinioPresigner` 与 `ReloadableAiConfig`；DB 中不存在某个 key 时，保持 `ConfigHolder` 的默认值。
3. **密钥留空语义**：管理端更新时若 `ai.apiKey` 或 `media.secretKey` 传空字符串 / `null`，表示**保留原值**不覆盖，避免仅修改 URL/模型时误清空已有密钥。

---

## 4. 管理员鉴权设计

* **配置项**：`conf/config.yaml` 新增 `admin.userIds: ""`（支持环境变量 `POMELO_ADMIN_USER_IDS`，逗号分隔多个 `userId`）。
* **鉴权逻辑**：
  1. 复用现有 `JwtTokenParser` 解析 `Authorization: Bearer <token>`（含 `TokenService` 黑名单/吊销校验）。
  2. 校验 `userId` 是否命中 `admin.userIds` 白名单；未登录返回 `401`，已登录但不在白名单返回 `403`。
* **前端感知**：`/api/user/login` 响应增加 `isAdmin: boolean`（`useAuthStore` 持久化与恢复时同步维护，并以服务端 `/api/admin/config` 实际校验为准）。

---

## 5. 后端接口与热更新实现

### 5.1 管理端 HTTP 接口（`ApiVerticle`）

| 方法与路径 | 用途 | 关键行为 |
|---|---|---|
| `GET /api/admin/config` | 读取当前 AI 与 OSS 配置 | `ai.apiKey` 与 `media.secretKey` 脱敏返回（如 `sk-****1234` + `hasApiKey` / `hasSecretKey` 标志） |
| `PUT /api/admin/config/ai` | 更新 AI 配置 | 校验 `format`（`echo`/`openai`/`anthropic`）、`baseUrl`、`maxTokens`；写库并发布 EventBus `scope=ai` |
| `PUT /api/admin/config/oss` | 更新 OSS 配置 | 校验 `endpoint`、`publicEndpoint`（合法 HTTP/HTTPS URL）、`bucket`、`accessKey`、TTL；写库并发布 EventBus `scope=oss` |
| `POST /api/admin/config/oss/test` | 探测新 OSS 连通性 | 使用请求体参数（`secretKey` 留空时取当前已生效密钥）临时构建 `MinioClient` 调用 `bucketExists`，返回延迟毫秒数与结果，不落库 |

### 5.2 热更新持有器

* **`ReloadableMinioPresigner`**（实现或包装 `MinioObjectPresigner`）：
  * 内部持有 `AtomicReference<MinioObjectPresigner>`，对外委托 `presignPut` / `presignGet` / `bucket()` 等方法。
  * 收到 EventBus `admin.config.reloaded`（`scope=oss`）时，从 DB 重新加载配置并构建新的 `MinioObjectPresigner` 实例原子替换，不影响正在进行的请求。
  * `ApiVerticle`（头像签名）与 `LogicVerticle`（`UploadService`、`MinioMediaUrlSigner`）共享或各自监听 EventBus 刷新，确保拆分独立 OSS 服务器后全链路立即切换到新 `endpoint` / `publicEndpoint`。
* **`ReloadableAiConfig`**：
  * `AtomicReference<AiConfig>` 持有当前配置；收到 EventBus `scope=ai` 时重载 `AiConfig`（以及 `stream.botUserIds`），`AiReplyService` 每次发起代答前读取最新配置。
* **`pomelo-ai` 同步**：
  * 服务端提供 `GET /api/ai/runtime-config`（仅允许 `stream.botUserIds` 中的 bot 账号携带 JWT 访问），`pomelo-ai` 启动后定期（如每 30 秒）拉取并在配置变化时热重建 LLM 客户端。

---

## 6. 前端管理页（`pomelo-web`）

1. **路由与权限保护**：
   * `src/App.tsx` 新增懒加载路由 `/admin`，由 `AdminRoute` 校验 `isLoggedIn && user?.isAdmin`。
   * `MainPanel` 左下角设置/菜单仅在 `user?.isAdmin` 为 `true` 时显示「管理后台」入口。
2. **管理页功能模块（`src/pages/Admin/index.tsx`）**：
   * **OSS 对象存储卡片**：展示并编辑 `endpoint`（服务端内网/私网地址，用于签发与建桶校验）、`publicEndpoint`（浏览器/App 访问地址，用于 presigned URL）、`bucket`、`accessKey`、`secretKey`（留空不改）、`putUrlTtlSeconds`、`getUrlTtlSeconds`；提供「测试连接」与「保存并热生效」按钮。
   * **AI 配置卡片**：展示并编辑 `format`（`echo` / `openai` / `anthropic`）、`baseUrl`、`apiKey`（脱敏提示 + 留空不改）、`model`、`maxTokens`、`botUserIds`。

---

## 7. 测试与验证计划

1. **后端单测（`pomelo-logic-server`）**：
   * 非管理员访问 `/api/admin/**` 返回 `403`，未登录返回 `401`。
   * 配置更新后 `GET /api/admin/config` 脱敏返回（不回显明文密钥），留空密钥字段保留原值。
   * EventBus 收到 `admin.config.reloaded` 后 `ReloadableMinioPresigner` 与 `ReloadableAiConfig` 原子切换到新配置。
2. **前端单测与构建（`pomelo-web`）**：
   * `AdminRoute` 权限拦截与管理员 API 封装单测。
   * `npm test` 与 `npm run build` 全部通过。
