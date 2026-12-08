# Pomelo

[![Vert.x](https://img.shields.io/badge/Vert.x-5.1.5-purple.svg)](https://vertx.io)
![Java](https://img.shields.io/badge/Java-21-blue.svg)
![Protocol](https://img.shields.io/badge/Protocol-Protobuf-green.svg)
![RTC](https://img.shields.io/badge/%E9%9F%B3%E8%A7%86%E9%A2%91-LiveKit-orange.svg)
![License](https://img.shields.io/badge/License-Apache%202.0-lightgrey.svg)

Pomelo 是一个基于 **Vert.x 5 + Java 21** 的分布式 IM（即时通讯）服务器：自定义 Protobuf 二进制协议、TCP/WebSocket 双网关、写扩散信箱与读融合时间线两种消息模型、**微信式 seqsvr 序列号服务**（多副本存储 + 租约故障迁移 + 仲裁路由），并内置 **LiveKit 音视频通话**与 **Prometheus/Grafana 可观测**。

## 目录

- [功能特性](#功能特性)
- [架构总览](#架构总览)
- [技术特色](#技术特色)
- [快速开始](#快速开始)
- [配置](#配置)
- [目录结构](#目录结构)
- [设计文档](#设计文档)
- [License](#license)

## 功能特性

### 消息

- **单聊 / 群聊**：文本、图片、语音、视频、文件、表情、合并转发、引用消息、@ 提及
- **离线消息**：按收件人信箱序号（seq）增量拉取，重连后自动补齐
- **会话历史**：按会话键 + 时间倒序游标分页（同毫秒消息以 id 决胜，翻页不丢不重）
- **消息可靠性**：发送幂等（客户端重试不产生重复消息、不重复消耗序号）、送达/已读状态回执
- **引用消息**：快照式引用块，点击可定位原消息；被引用消息被清理后仍可读
- **合并转发**：多条消息打包为「聊天记录」卡片，展开逐条查看，内嵌媒体自动签名
- **群已读**：消息级已读人数（圈内数字）与「全部已读」态，由群成员已读游标本地推导

### 音视频通话

- **1:1 与群聊通话**：信令走 IM 长连接，媒体面为 LiveKit SFU（WebRTC，UDP 直连 + TCP/TURN 回退）
- **通话状态机**：振铃超时（45s）自动结束并写未接记录，单通硬上限 2 小时，群聊通话默认上限 5 人
- **事件兜底**：通话状态 Redis 在线态 + PostgreSQL 落库（`im_call`），LiveKit webhook 事件兜底对齐

### 媒体

- 对象存储直传：客户端拿 **presigned PUT** 直传（不经业务服务器），读侧由服务端注入 **presigned GET**
- 视频消息**自动抓帧生成封面**（本地 canvas 抓帧 → 上传 → 服务端签名注入缩略图）
- 媒体内容只存稳定对象 key，URL 由服务端读侧签名，支持引用/合并转发内嵌媒体的**递归签名**

### 关系链与群组

- 好友：搜索、申请、接受、删除，全链路实时通知
- 群组：创建、邀请（限好友）、群信息/成员列表、我的群、群名修改（群主/管理员）、群公告、禁言、踢人、转让、解散，成员变更实时通知
- 群消息已读：成员级已读水位（`last_read_seq`），一次查询覆盖全群

### 账号与认证

- 注册 / 登录：JWT（HS256）签发与验签 + Redis 黑名单（登出即时失效）
- 密码修改、邮箱绑定/更换
- 找回密码：邮箱验证码两段式（验证码 10 分钟有效、发送冷却 60s；未配置邮件服务时相关接口返回 503，不影响其他功能）
- 服务条款：版本化条款文本（公开接口，登录页可读）

### 多端与推送

- 按 `userId:platform` 端型槽位路由（web / android / ios / unknown），集群共享
- **同端型互踢**：同平台新登录顶掉旧连接（`KICK_OFFLINE`，跨节点经 `gateway.kick.<nodeId>`）；**跨端型共存**：多设备同时在线
- 推送扇出至全部在线端型、**精确投递到所在网关节点，不做广播兜底**；离线/失联场景由客户端 seq + ACK + PULL 离线同步补偿
- 发送者自己的多端收到携带 `client_msg_id` 的回显，客户端据此合并乐观更新的本地气泡

## 架构总览

```text
                        ┌──────────────┐
   Client ──TCP/WS──▶   │   Gateway    │  会话注册 / 身份规范化 / 推送投递
                        └──────┬───────┘
                               │ Vert.x EventBus（Redis Cluster Manager）
                        ┌──────▼───────┐
                        │ Logic Server │  C2C/C2G · 好友 · 群组 · 拉取 · ACK · 通话 · 上传
                        └──┬────┬───┬──┘
                           │    │   │
              ┌────────────▼┐ ┌─▼───▼─────┐ ┌──────────────┐
              │ PostgreSQL  │ │   Redis   │ │ Object Store │
              │ 消息/群/好友 │ │ 会话/黑名单│ │ (S3/MinIO)   │
              └─────────────┘ └───────────┘ └──────────────┘
                           │
                    ┌──────▼──────────────────────────────┐
                    │ seqsvr：Alloc × N → Store × M(多副本) │
                    │          ↑ Mediate（仲裁/路由分配）  │
                    └─────────────────────────────────────┘

   音视频通话：信令走 IM 长连接（Client ↔ Logic），媒体面 Client ↔ LiveKit SFU（WebRTC）
   可观测：gateway :10104 · seqsvr-alloc :10105 · seqsvr-mediate :10106 · logic /metrics
          → Prometheus（15s 抓取 + 告警规则）→ Grafana 看板
```

### 模块

| 模块 | 职责 |
|---|---|
| `pomelo-common` | 线协议 `ImMessage`、Protobuf 编解码注册表、配置、会话路由表、JWT、推送信封、指标、生成代码 |
| `pomelo-gateway` | TCP/WS 网关、连接与会话管理、身份规范化、EventBus 转发、推送投递 |
| `pomelo-logic-server` | 业务服务（单聊/群聊/好友/群组/拉取/ACK/通话/上传）、PostgreSQL 仓储、HTTP API、Snowflake ID |
| `pomelo-seqsvr` | 序列号服务：alloc（发号）/ store（持久化）/ mediate（仲裁）/ client（SDK） |
| `pomelo-benchmark` | 压测客户端与指标采集 |

## 技术特色

### 1. 多端会话与精确推送（无广播兜底）

- 会话路由表按 `userId:platform` 槽位集群共享：同端型单会话（新认证踢旧连接），跨端型并存；推送对每个在线端型扇出
- 推送只走精确路由（目标用户的连接所在网关节点）；目标离线或节点失联时**直接丢弃，不做广播兜底**——消息可靠性由 seq + ACK + PULL 离线同步保证
- 路由删除为条件删除：节点宕机、迟到断连不会误删其他节点上的新会话路由

### 2. seqsvr：写扩散信箱 + 读融合时间线

单聊与群聊采用**两种不同的序号语义**，各自匹配其扩散模型：

| | 单聊 | 群聊 |
|---|---|---|
| 扩散模型 | 写扩散信箱 | 读融合时间线 |
| 序号维度 | **收件人**（每人独立水位） | **群**（全群共享一条流） |
| 已读模型 | 消息级状态（送达/已读） | 成员级已读水位 `last_read_seq` |

发号服务本身对齐微信 seqsvr 设计：

- **号段分配**：按 section 批量预分配 max_seq，内存惰性递增，按需持久化
- **多副本存储**：NRW 语义（写 W 份确认、读 R 份取最大值合并），mmap 落地
- **租约与故障迁移**：每 4s 同步路由表；连续 15s 读不到存储即停发号（防序号回退重发）；新增号段延迟 `2×同步周期` 激活（保证旧持有者已停止）
- **仲裁路由**：Mediate 按节点数均匀分片、心跳超时重排；**路由版本持久化先行**，避免重启后版本倒退
- **客户端自愈**：路由缓存按版本单调采纳，连续过期时强制采纳服务端路由 / 向 Mediate 全量拉取（版本倒退逃生通道）

### 3. 发送幂等：数据库唯一键兜底

消息表以**幂等唯一键**做重试去重，`INSERT ... ON CONFLICT DO NOTHING` 原子保证：

- 单聊：`UNIQUE (sender_id, client_msg_id)`
- 群聊：`UNIQUE (group_id, sender_id, client_msg_id)`

客户端超时重发、断线补发复用同一 `client_msg_id`，命中冲突即返回原消息（原序号、原消息 ID），**不重复落库、不重复发号、不重复推送**。

### 4. 消息模型：引用与转发都是「包装型消息」

- `MSG_TYPE_REPLY = 9`：content 为 `{reply: 快照, body: 原消息}`
- `MSG_TYPE_FORWARD = 8`：content 为 `{标题, items: [消息快照]}`

快照由客户端生成、服务端零特判透传；**媒体 URL 由服务端读侧递归注入**（引用体、转发条目内的对象 key 逐层签名）。旧客户端遇到未知类型只降级显示，不崩溃。

### 5. 音视频通话：IM 信令 + LiveKit 媒体面

- 通话控制（邀请/接受/挂断/忙线/超时）走 IM 长连接信令；媒体面由客户端直连 LiveKit SFU，服务端只签发 access token 与房间名
- 通话态双层存储：Redis 在线态（振铃/接通）+ PostgreSQL `im_call` 记录（参与方、时长、结束原因）；LiveKit webhook 事件兜底对账，信令丢失也能正确收尾
- 服务端侧硬保护：振铃超时自动结束并写未接、单通最大时长到点强制结束、房间人数上限（SFU 层拒绝超额入会）

### 6. 身份信任链：网关是唯一身份来源

- 未认证连接**只放行**心跳与认证（认证时限 30s），其余命令一律拒绝
- 已认证连接的 `userId`/`userName`/`nickname` 由网关**无条件覆写**为令牌解析结果，客户端伪造无效
- 归属类查询/更新在 SQL 层再带一次归属条件（纵深防御）

### 7. 网关健壮性

- **帧校验**：长度前缀与解析边界双重校验（单帧上限 2MB），非法帧即断连
- **写背压**：有界写队列 + drain 回调，慢消费者主动断连，防止 OOM
- **会话竞态**：顶号后旧连接的迟到断连事件不会误删新会话；跨节点迁移不回删新路由
- **空闲回收**：连接 120s 不活跃即回收（心跳默认 30s），未认证连接不参与心跳、由独立认证时限兜底

### 8. 群已读：O(1) 查询 + 本地推导

后端一次返回全群 `user_id → last_read_seq`，客户端本地推导每条消息的已读人数（`lastReadSeq >= seq` 的成员数）。相比按消息逐条查询，请求量从 O(消息数) 降到 O(1)，且覆盖历史消息。

### 9. 传输层加密（TLS）

- 网关与 HTTP API 支持 TLS（同一张证书，`tls.enabled` 开关驱动）：TCP 9000 走 TLS 握手、WebSocket 9001 走 `wss://`、HTTP API 8888 走 `https://`
- 证书与私钥通过 `tls.certPath` / `tls.keyPath` 指定；本地/内网联调可用 `./scripts/gen-dev-cert.sh` 生成自签名证书（`deploy.sh` 自动调用），生产替换为受信 CA 证书
- **公网 demo 形态下 TLS 在边缘统一终结**：Caddy（layer4 + HTTP 反代）持有 Let's Encrypt 证书，网关本体为明文（见[快速开始 → 公网部署形态](#公网部署形态deploydemo)）
- 前端按页面协议自动派生 `ws://` / `wss://`，可用 `VITE_WS_URL` 覆盖

### 10. 可观测性：指标 + 告警 + 看板开箱即用

- 各服务内置指标：gateway admin `:10104`、seqsvr-alloc `:10105`、seqsvr-mediate `:10106`、logic `https://:8888/metrics`
- Prometheus 15s 抓取 + 告警规则（`deploy/prometheus/`）；Grafana 数据源与 `im-overview` 看板自动 provisioning
- 开发环境 Grafana 匿名只读；生产（demo overlay）关闭匿名、强制登录

## 快速开始

### 一键部署（Docker Compose）

前置：Docker、JDK 21。

```bash
# 构建 5 个服务镜像（Jib，无需 Dockerfile）并启动全部服务
JAVA_HOME=/path/to/jdk21 ./deploy.sh

# 仅重建某个服务（-am 自动带上游依赖）
./deploy.sh pomelo-logic-server
```

启动内容：**14 个常驻容器**（logic + gateway、seqsvr ×6、PostgreSQL、Redis、对象存储、LiveKit、Prometheus、Grafana）+ **2 个一次性初始化任务**（`db-migrate` 每次 `up -d` 幂等收敛 schema——新库建表、老卷补列；`minio-init` 确保媒体 bucket 存在）。

启动后：

| 服务 | 端口 | 说明 |
|---|---|---|
| HTTP API | 8888 | 注册 / 登录 / 资料 / 好友 / 找回密码（`https://`），兼 Prometheus `/metrics` |
| TCP 网关 | 9000 | 自定义二进制协议；宿主绑定默认仅 127.0.0.1，公网形态让位给 Caddy layer4 |
| WebSocket 网关 | 9001 | 二进制帧（`wss://`） |
| PostgreSQL | 127.0.0.1:5432 | 消息 / 群 / 好友 / 通话记录 |
| Redis | 127.0.0.1:6379 | 集群 EventBus / 黑名单 / 路由表 / 通话态 |
| 对象存储 | 127.0.0.1:9002 / 9003 | S3 API / Web 控制台 |
| seqsvr-mediate | 127.0.0.1:10106 | 路由表 `/router`、节点状态 `/nodes` |
| LiveKit | 7880 / 7881 / 3478 / 30000-30100 | 信令（经反代 `/lk`）/ ICE TCP 回退 / TURN / 媒体 UDP |
| Prometheus | 127.0.0.1:9090 | 指标抓取与告警 |
| Grafana | 127.0.0.1:3000 | 看板（开发环境匿名只读） |

### 公网部署形态（deploy/demo）

生产/演示环境在基础 compose 之上叠加 `deploy/demo`：自建含 layer4 模块的 Caddy 统一 TLS 边缘——

- **主域**：前端 SPA 静态资源 + `/api` 反代 + `/ws`（WebSocket）+ `/lk`（LiveKit 信令）
- **原生 TCP 长连接**走 layer4 `:9000`：边缘终结 Let's Encrypt 证书（按 SNI 放行主域，挡扫描器直连），明文转发容器内网 `gateway:9000`（此形态网关 `POMELO_TLS_ENABLED=false`）
- **对象存储子域**：presigned URL 直连 MinIO S3；**Grafana 子域**：强制登录
- 完整步骤见 [docs/2026-09-14-demo-deploy.md](docs/2026-09-14-demo-deploy.md)

### 本地构建与测试

```bash
./mvnw clean package                 # 构建全部模块
./mvnw clean test                    # 运行全部测试
./mvnw test -pl pomelo-gateway -am   # 单模块测试（-am 带上游）
./mvnw protobuf:compile              # 由 .proto 生成 Java 源码
```

说明：

- 需要 **JDK 21**（`JAVA_HOME` 指向 21）
- 依赖 Redis 的测试使用 Testcontainers（需 Docker）；`RedisIdGeneratorTest` 为遗留用例，可用 `-Dtest='!RedisIdGeneratorTest'` 跳过
- 修改 `.proto` 后需重新生成：后端 `./mvnw protobuf:compile`；前端 `npm run proto`

### 客户端

- [pomelo-web](https://github.com/ShadowBrook/pomelo-web)（React 19 + Vite + Zustand + protobufjs）：通过 9001 端口的二进制帧协议与服务端通信
- pomelo-android：Android 客户端（LiveKit 信令地址经 `adb reverse` 直连真机）

## 配置

配置优先级（低 → 高）：

1. `conf/config.yaml`（默认值）
2. 环境变量 `POMELO_*`（下划线转嵌套路径，如 `POMELO_DATABASE_HOST=pg` → `database.host`）
3. 系统属性 `-D`

常用配置项：

| 键 | 说明 |
|---|---|
| `gateway.tcp.port` / `gateway.websocket.port` | 网关端口 |
| `gateway.auth.timeoutMs` / `gateway.idleTimeoutSeconds` | 认证时限（30s）/ 空闲回收（120s） |
| `api.http.port` | HTTP API 端口 |
| `database.*` / `redis.*` | 存储连接 |
| `jwt.secret` / `jwt.ttlSeconds` | 令牌密钥与有效期（内置占位密钥拒绝启动，由 `deploy.sh` 随机生成注入） |
| `tls.enabled` / `tls.certPath` / `tls.keyPath` | 服务端 TLS 开关与 PEM 证书路径 |
| `call.*` | 振铃超时 / 单通上限 / 群聊通话人数上限 |
| `livekit.*` | SFU 信令地址、Twirp API、API Key/Secret（占位密钥拒绝启动）、token TTL |
| `media.*` | 对象存储端点、bucket、presigned TTL、大小与扩展名白名单 |
| `mail.*` | 找回密码邮件（留空不启用，接口返回 503）；验证码有效期与发送冷却 |
| `snowflake.*` | workerId 解析（环境变量 / Redis 租约；静态 workerId 须显式放行） |
| `seqsvr.*` | 发号服务（节点 ID、号段、租约、副本数 W/R、admin 端口） |
| `message.pullLimit` / `friend.searchLimit` | 拉取与搜索上限 |

## 目录结构

```text
pomelo/
├── pomelo-common/          # 协议、编解码、配置、路由表、JWT、指标
├── pomelo-gateway/         # TCP/WS 网关与会话管理
├── pomelo-logic-server/    # 业务服务 + PostgreSQL 仓储 + HTTP API
├── pomelo-seqsvr/
│   ├── pomelo-seqsvr-client/   # 客户端 SDK（路由缓存与自愈）
│   ├── pomelo-seqsvr-store/    # 多副本持久化（mmap + NRW）
│   ├── pomelo-seqsvr-mediate/  # 仲裁与路由分配
│   └── pomelo-seqsvr-server/   # 发号服务
├── pomelo-benchmark/       # 压测
├── db/schema.sql           # 建表 + 幂等迁移（分区 + 索引 + 幂等唯一键；db-migrate 每次启动执行）
├── conf/                   # config.yaml、livekit.yaml、*.env.example（密钥不入库，deploy.sh 随机生成）
├── deploy/
│   ├── demo/               # 公网形态：Caddyfile（layer4 + 双域名）+ compose overlay
│   ├── prometheus/         # 抓取配置 + 告警规则
│   └── grafana/            # 数据源 / im-overview 看板自动 provisioning
├── scripts/                # 开发证书生成、压测数据清理等辅助脚本
├── docs/                   # 设计与事故分析文档
└── deploy.sh               # 一键构建镜像 + 启动
```

## 设计文档

- [消息模型与会话键设计](docs/2026-09-08-message-model-and-conversation-key-design.md) — 写扩散信箱 / 读融合时间线、会话键选型
- [引用与转发消息设计](docs/2026-09-08-reply-and-forward-message-design.md) — 包装型消息、快照与递归签名
- [取消推送广播兜底设计](docs/2026-09-18-remove-push-broadcast-design.md) — 精确投递 + seq/PULL 补偿的可靠性模型
- [seqsvr 订阅丢失事故分析](docs/2026-09-07-seqsvr-subscription-loss-incident.md) — 三层根因与加固方案
- [音视频通话可行性](docs/2026-09-11-livekit-calling-feasibility.md) / [实施方案](docs/2026-09-11-livekit-calling-plan.md) — LiveKit 选型与信令/媒体面拆分
- [IM 指标与告警计划](docs/2026-09-17-im-metrics-plan.md) — 指标体系与 Grafana 看板
- [Demo 部署指南](docs/2026-09-14-demo-deploy.md) — 公网 TLS 边缘、双域名与端口暴露面
- [网关与逻辑层架构](docs/gateway-logic-architecture.md)
- [单聊消息链路](docs/c2c-message-flow.md)

## License

Apache License 2.0
