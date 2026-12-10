# Pomelo 后端重点优化与演进方向深度分析报告

- **日期**：2026-12-10
- **分析基线**：`fix/code-review-2026-12-08` @ `4105452`
- **前置背景**：[2026-12-08 全仓后端代码评审报告](./2026-12-08-backend-code-review.md) 中的全部 9 项严重问题（S1–S9）及首批高优项（A1、B4、B5、C3、D1、D2、F1、F5、CI）已完成修复。
- **分析范围**：面向下一阶段稳定性加固、性能上限提升、安全收敛与架构演进，逐一对照最新源码与历史规划文档做事实核查，给出根因剖析、设计方案与分波次排期建议。

---

## 一、执行摘要与优先级总览

经过逐文件源码核查与历史设计文档对账，得出两项核心结论：

1. **架构底盘扎实，剩余风险集中在「高负载/异常边界」**：网关身份信任链、消息幂等、NRW 多副本发号与 AI 流式收尾均已闭环；剩余隐患主要体现在 **EventLoop 阻塞、缺少显式调用超时、跨状态源竞态、路由表落盘非原子、安全细节缺口** 五类边界场景。
2. **部分历史规划文档状态已落后于代码现状**：`docs/TODO.md` 中标注「整体尚未实施」的 `2026-08-20-scale-readiness-plan.md`，实际上已完成约半数关键底座（Snowflake 单例 + Redis 租约 workerId、3 副本 Store NRW、去广播兜底、`RedisIdGenerator` 清理）；`2026-09-11-livekit-calling-plan.md` 中归入 Phase 4 的群聊通话也已落地 v1。后续排期应基于**真实剩余缺口**推进，避免重复规划。

### 优先级矩阵

| 波次 | 主题 | 涉及项 | 风险/收益特征 | 预计改动面 |
|---|---|---|---|---|
| **Wave 1（立即执行）** | 低成本高收益稳定性与安全修复 | Store 路由表原子落盘（C2）、验证码原子消费（A4）、配置日志脱敏（E8）、`SessionRegistry` 索引（E5）、EventBus/seqsvr 显式超时（E2/C1）、`.gitignore` 卫生 | 改动极小，直接消除数据损坏、密钥泄露、雪崩挂起与安全缺陷 | 小（局部文件，无协议变动） |
| **Wave 2（近期加固）** | 并发竞态与 EventLoop 解耦 | AI 代答与 Bot 原子认领（B2）+ 配额原子化（B6）、认证先注册后回包（E1）、`StoreManager` 异步/攒批刷盘（C6）、`AllocManager.curSeqs` 空闲驱逐、`SnowflakeIdGenerator` 时钟回拨处理（B7） | 消除高并发热点、长跑 OOM 与偶发双答/漏答 | 中（跨 2–3 模块，含单测） |
| **Wave 3（扩容就绪）** | 水平扩缩容与高可用收口 | `MediateManager` 增量 Rebalance、compose healthcheck、PG 连接预算/PgBouncer、Redis Sentinel 高可用演练、`pullRouterFromMediate` 单飞 | 支撑多实例弹性扩缩与单点故障自愈 | 中～大（含部署配置与混沌演练） |
| **Wave 4（业务演进）** | 新能力扩展 | LLM 流式回复扩展至群聊（C2G）、音视频 Phase 4（多设备同振、通话记录查询 API、屏幕共享/录制） | 面向产品体验扩展，需前后端协同 | 大（含协议扩展与多端联调） |

---

## 二、方向一：核心并发与性能细节

### 2.1 EventLoop 阻塞风险

Vert.x 核心性能模型依赖 EventLoop 线程永不长时间阻塞。当前代码库仍有两处隐藏的阻塞点：

#### 1）`SnowflakeIdGenerator` 时钟回拨同步等待（评审 B7）

- **现状定位**：`pomelo-logic-server/src/main/java/com/github/moxib/pomelo/logic/id/SnowflakeIdGenerator.java:83-107`
- **问题分析**：
  - `nextId()` 是 `synchronized` 方法，被 `C2CService`、`C2GService`、`GroupManagementService`、`StreamService`、`CallService`、`ApiVerticle` 等在 **EventLoop 线程**上直接调用。
  - 当检测到 NTP 校准或虚拟机时钟回拨且 `backward <= 5000ms` 时，代码持有锁并循环执行 `Thread.sleep(10)`，最长可阻塞 **5 秒**。
  - 在此期间，同一 EventLoop 上全部 HTTP/IM 消息处理、心跳与 Redis/PG 回调全部冻结，叠加锁竞争还会卡住其他调用线程。
- **改进方案**：
  - **推荐方案（轻量无阻塞：逻辑时间借位）**：对于短回拨（如 `≤ 500ms` 或 `≤ 2000ms`），不再 `Thread.sleep`，而是继续沿用 `lastTimestamp` 递增 `sequence`（每毫秒 4096 个槽位，足以消化数秒的常规流量）；若同一逻辑毫秒的 4096 槽位耗尽，再将逻辑时钟 `+1ms` 向前微调（同时打告警指标 `im.snowflake.clock.backward.ms`）。仅当回拨超过阈值（如 `> 5000ms`）时快速失败抛异常。
  - **收益**：彻底消除 EventLoop 同步睡眠，且不改变调用方同步返回 `long` 的接口签名。

#### 2）`StoreManager` 号段提升在事件循环上同步 `force()`（评审 C6）

- **现状定位**：
  - `pomelo-seqsvr/pomelo-seqsvr-store/src/main/java/com/github/moxib/pomelo/seqsvr/store/StoreVerticle.java:91-97`
  - `pomelo-seqsvr/pomelo-seqsvr-store/src/main/java/com/github/moxib/pomelo/seqsvr/store/StoreManager.java:106-126`
- **问题分析**：
  - `StoreVerticle` 是标准 EventLoop Verticle，所有 `loadMaxSeqsData`、`saveMaxSeq`、`loadRouteTable`、`saveRouteTable` 均在同一条事件循环线程串行执行。
  - 每次 `setSectionMaxSeq` 触发号段提升时，都会直接调用 `sectionMaxSeqsBuf.force()`（同步刷盘 `msync`）。
  - 在云盘/容器宿主机 I/O 抖动或新号段冷启动集中提升时，单次 `msync` 若延迟数百毫秒至数秒，会同步阻塞同节点的 `loadRouteTable` 心跳/租约续期响应；若 2/3 副本同时发生磁盘抖动，可能连锁诱发 AllocSvr 租约超时停服。
- **改进方案**：
  - **短期解耦**：将 `saveMaxSeq` 与 `saveRouteTable` 的磁盘刷盘通过有序 Worker 执行器（`vertx.createSharedWorkerExecutor("store-io", 1)`，单线程保持严格写序）异步执行，不阻塞 `loadRouteTable` / `loadMaxSeqsData` 的内存读路径。
  - **中期优化（按压测信号触发）**：引入 5–10ms 的 **Group Commit（攒批刷盘）**：先写入 mmap 缓冲区并挂入待刷盘 Promise 队列，定时或满批执行一次 `force()` 后统一回复该批次所有调用方，在保证「返回成功即已落盘」强语义的前提下大幅降低 IOPS。

---

### 2.2 网关热点、超时放大与认证时序

#### 1）`SessionRegistry.getSessionsByUserId` 全表遍历（评审 E5）

- **现状定位**：`pomelo-gateway/src/main/java/com/github/moxib/pomelo/gateway/handler/SessionRegistry.java:90-99`
- **问题分析**：
  - 当 `PushEnvelope.targetPlatform` 为空（单聊/群聊常规推送与广播到用户全端型均为此路径）时，`MessageDispatcher.deliverToConnection` 会调用 `sessionRegistry.getSessionsByUserId(userId)`。
  - 当前实现直接遍历 `sessions.values()` 全量扫描，时间复杂度为 $O(\text{本节点在线连接数})$。单节点 1 万连接、每秒 5000 次推送时，每秒会产生 5000 万次迭代与字符串比较，迅速成为 CPU 瓶颈。
- **改进方案**：
  - 在 `SessionRegistry` 中增加二级索引：`ConcurrentMap<String, ConcurrentMap<String, Session>> userSessions`（`userId -> (platform -> Session)`）。
  - 在 `register` 和 `unregisterByConnection` 中用 `compute` 原子维护该索引，使 `getSessionsByUserId` 降至 $O(\text{该用户端数})$（常数级，通常 1–3）。

#### 2）网关转发与 `SeqClientService` 缺少显式短超时（评审 E2、C1）

- **现状定位**：
  - `pomelo-gateway/src/main/java/com/github/moxib/pomelo/gateway/handler/MessageDispatcher.java:186`
  - `pomelo-seqsvr/pomelo-seqsvr-client/src/main/java/com/github/moxib/pomelo/seqsvr/client/SeqClientService.java:150, 184`
- **问题分析**：
  - 两处 `vertx.eventBus().request(...)` 均未传入 `DeliveryOptions`，使用 Vert.x 默认的 **30 秒** 超时。
  - 在 `SeqClientService` 中，单次取号最多可经历 `HARD_MAX_ATTEMPTS = 4` 次尝试，叠加传输失败回退共享地址和 `pullRouterFromMediate`，最坏挂起时间可达 **120–150 秒**；外层 `C2CService` / `C2GService` 与网关转发也没有更短的总预算，在下游节点假死时会导致大量请求积压、客户端长时间无反馈。
- **改进方案**：
  - 建立分级超时预算（可经 `conf/config.yaml` 配置）：
    - `SeqClientService` 单次 RPC（`send` / `pullRouterFromMediate`）：`DeliveryOptions.setSendTimeout(2000)`（2s），单次取号总耗时可控在 6–8s 内。
    - `MessageDispatcher` 转发到 `logic.*`：`DeliveryOptions.setSendTimeout(5000)`（5s；对于可能较慢的接口如 `logic.call` 可按需放宽到 8–10s）。
  - 补充超时与失败计数指标 `im.gateway.dispatch.error.total{address,reason}`，便于告警区分超时与业务错误。

#### 3）认证成功响应早于会话注册发出（评审 E1）

- **现状定位**：`pomelo-gateway/src/main/java/com/github/moxib/pomelo/gateway/handler/MessageDispatcher.java:186-193, 227-286`
- **问题分析**：
  - 收到 `logic.auth` 返回 `AUTH_RESP(code=0)` 后，`dispatch` 同步执行 `handleSessionUpdates(...)`（内部发起**异步** `jwtParser.validate`），紧接着立刻执行 `connection.write(respBuf)`。
  - 若客户端收到 `AUTH_RESP` 后立即在下一个 TCP 分片发出 `PULL_REQ` 或 `C2C_REQ`，在极端调度下网关尚未完成 `sessionRegistry.register(...)`，该请求会因「未认证连接」被 `UNAUTHORIZED` 拒绝。
  - 另外，如果网关侧 `jwtParser.validate` 意外失败，仅打印一条 `WARN` 日志，客户端已被告知认证成功但连接处于永久未认证状态。
- **改进方案**：
  - 让 `handleSessionUpdates` 返回 `Future<Void>`：对于 `CMD_AUTH_RESP` 成功路径，等待 `jwtParser.validate` + 本地 `sessionRegistry.register` 完成后再 `connection.write(respBuf)`（`routeTable.register` 仍可后台异步完成，不阻塞首包响应）；若网关侧验签失败，直接向客户端返回错误帧并断开连接，消除半认证态。

---

### 2.3 AI 机器人与服务端代答的互斥竞态（评审 B2 & B6）

- **现状定位**：
  - `pomelo-logic-server/src/main/java/com/github/moxib/pomelo/logic/service/C2CService.java:157-158, 195-213`
  - `pomelo-logic-server/src/main/java/com/github/moxib/pomelo/logic/service/AiReplyService.java:85-127`
  - `pomelo-ai/src/main/java/com/github/moxib/pomelo/ai/bot/NotifyHandler.java:94-119`
  - `pomelo-logic-server/src/main/java/com/github/moxib/pomelo/logic/infrastructure/RedisAiStateStore.java:94-108`
- **问题分析**：
  1. **双在线检查竞态（B2）**：`C2CService` 先调用 `publishC2CNotify(...)`（异步查 `SessionRouteTable` 并推给 Bot），紧接着异步调用 `aiReplyService.shouldAnswer(botId)`（再次查 `SessionRouteTable` 判断 Bot 是否离线）。
     - **窗口 A（双答/资源浪费）**：推送时 Bot 在线并收到了 `C2CNotify`，随后毫秒级内 Bot 断线重连，`shouldAnswer` 查到离线启动服务端代答；尽管最终落库有 `stream_id` 幂等键保护，但客户端会看到两路交错的打字机分片（且浪费双方 LLM Token）。
     - **窗口 B（漏答）**：推送时 Bot 离线推送被丢弃，毫秒级内 Bot 完成重连上线，`shouldAnswer` 查到在线而放弃代答，导致该条用户提问永久无回复。
  2. **配额扣除顺序与原子性（B6）**：
     - `AiReplyService.answer` 先 `tryAcquireDailyQuota` 再 `tryAcquireStreamSlot`，用户并发连发两条消息时，第二条被单流锁拦截（回复「上一条还在生成中」），却依然白扣了一次日配额。
     - `RedisAiStateStore.tryAcquireDailyQuota` 使用两次独立命令 `INCR` + `EXPIRE`；若 `INCR` 返回 1 后 Redis 断连导致 `EXPIRE` 失败，该键将永不过期（虽含日期后缀，但会造成死键残留）。
  3. **消息类型不一致（D4）**：`C2CService.maybeAnswerServerSide` 同时接受 `MSG_TYPE_TEXT` 与 `MSG_TYPE_MARKDOWN`，而 `pomelo-ai` 的 `NotifyHandler:100` 仅处理 `MSG_TYPE_TEXT`，导致用户发 Markdown 时 Bot 在线不回、Bot 离线反而会回。
- **改进方案**：
  - **引入流归属原子认领（根治 B2）**：在 `StreamStateStore`（Redis `stream:expect:{streamId}`）增加 `owner` 字段（初始 `UNCLAIMED`）：
    - `StreamService` 收到 Bot 上行首片时，原子 CAS 将 `owner` 从 `UNCLAIMED` 置为 `BOT`（若已是 `SERVER` 则返回 `CONFLICT`/拒绝，Bot 立即停止生成）。
    - `AiReplyService` 启动前先原子 CAS 将 `owner` 从 `UNCLAIMED` 置为 `SERVER`；若 Bot 已认领则直接放弃代答。
    - 针对「窗口 B（推送时离线、判定时上线）」：最彻底的做法是让 `C2CService` 在**发送前做一次在线快照**（仅当判定离线时才走代答并直接标 `owner=SERVER`，且此时不向 Bot 推送或由 `owner` 挡住 Bot），把两次独立查询收敛为一次决策 + Redis 原子兜底。
  - **修复 B6**：调换为「先抢单流锁 → 再扣日配额」，并将日配额的 `INCR + EXPIRE` 合并为单条 Lua 脚本（原子执行）。
  - **对齐 D4**：统一 Bot 与服务端代答的触发消息类型（均为 `TEXT` / `MARKDOWN`）。

---

### 2.4 取序号与落库的乱序窗口（评审 B1）

- **现状定位**：`C2CService.java:137, 154`、`C2GService.java:155, 159`
- **问题分析**：
  - 同一收件人（或同一群）并发收到两条消息：请求 A 拿到 `seq=101`，请求 B 拿到 `seq=102`；若 B 先于 A 完成 PostgreSQL 写入与推送，客户端收到 `seq=102` 后把本地水位推进到 `102`，随后即使触发增量 `PULL(sinceSeq=102)` 也会永久跳过晚提交的 `seq=101`。
- **改进方案（成本权衡）**：
  - 服务端加「按收件人/群串行化落库锁」会大幅伤及吞吐且跨多 Logic 节点需要分布式锁，不推荐。
  - **推荐做法（业界通行）**：
    1. 服务端暴露轻量空洞检测或允许客户端按 `sinceSeq` 补拉时采用 **有序缓冲窗口**（如客户端收到跳跃 `seq` 时不立刻推进持久水位，延迟 200–500ms 等待乱序到达，超时后再从 `lastContiguousSeq` 补拉一次）。
    2. 在 `C2CService` / `C2GService` 缩短 `fetchNextSequence` 到 `messageRepo.save` 之间的中间操作，尽可能压缩乱序窗口。

---

## 三、方向二：存储持久化与安全加固

### 3.1 `StoreManager` 路由表落盘非原子与防旧版本覆盖（评审 C2）

- **现状定位**：`pomelo-seqsvr/pomelo-seqsvr-store/src/main/java/com/github/moxib/pomelo/seqsvr/store/StoreManager.java:84-93, 151-156`
- **问题分析**：
  - `saveCacheRouter` 直接调用 `Files.writeString(routeTablePath, json)`，存在三重缺陷：
    1. **非原子写**：写到一半容器被强杀或断电，会留下截断的半截 JSON 文件；重启构造 `StoreManager` 时 `RouterJsonCodec.decode` 直接抛异常导致该副本无法启动。
    2. **未刷盘**：未对文件和父目录做 `fsync`，宿主机掉电可能回退为空文件或旧内容。
    3. **不校验版本单调性**：若 Mediate 异常重启或发生网络延迟包乱序，低版本路由表会直接覆盖高版本文件，打破「路由版本只增不减」的不变量。
- **改进方案**：
  1. 版本校验：在 `saveCacheRouter` 入口判断 `if (cacheRouter != null && router.getVersion() < cacheRouter.getVersion())` 直接拒绝写入并记录告警。
  2. 原子落盘流程：写入同目录临时文件 `router_{begin}_{size}.dat.tmp` → `FileChannel.force(true)` 刷盘 → `Files.move(tmp, routeTablePath, REPLACE_EXISTING, ATOMIC_MOVE)` → 对父目录 `fsync`（可选，Linux 支持）。
  3. 同步纳入 2.1.2 的单线程 Worker 异步化（保证串行执行，无临时文件并发冲突）。

### 3.2 账号与找回密码安全加固（评审 A4、A5、A2、A3）

- **现状定位**：`pomelo-logic-server/src/main/java/com/github/moxib/pomelo/logic/ApiVerticle.java:222-253, 387-502`
- **问题分析**：
  1. **验证码并发复用（A4，高优先）**：`passwordResetConfirm`（`:468-496`）先 `GET` 校验验证码，再异步更新 PG 密码，成功后再 `DEL`。在 PG 更新耗时窗口内，同一验证码可被并发多次提交。
  2. **发信失败不释放冷却（A5）**：`passwordResetRequest`（`:412-434`）先 `SET NX EX` 占位冷却键，若 `mailService.send` 失败返回 502，冷却键未被删除，用户被迫干等 60 秒。
  3. **用户名枚举与防爆破（A2）**：登录接口明确区分「用户名不存在」与「密码错误」（`:231, :235`），且登录、注册、找回密码均无 IP/账号维度的频率限制。
  4. **改密/重置后旧 JWT 仍有效（A3）**：JWT 默认 24h 有效，修改或重置密码后已签发 token 未失效（虽注释注明取舍，但在账号疑似被盗场景存在隐患）。
- **改进方案**：
  - **A4（原子消费验证码）**：用一段 Redis Lua 脚本原子完成「检查存在性 → 比对 code → 匹配则直接 `DEL`（并清 `try`/`cd`）返回成功；不匹配则 `INCR try` 并在 `>= 5` 时删 `code` 返回剩余状态」。仅当 Lua 返回匹配且已删除时才执行 `UPDATE_PASSWORD_SQL`（若 PG 极罕见失败，用户重新获取即可，绝不牺牲一次性语义）。
  - **A5**：`mailService.send` 的 `onFailure` 分支主动 `DEL` 冷却键和验证码键。
  - **A2**：登录错误文案统一改为「用户名或密码错误」；在 `ApiVerticle` 接入基于 Redis 滑动窗口或令牌桶的轻量限流中间件（按 `IP + 接口` 限流登录/注册/找回密码，如 10 次/分钟）。
  - **A3（可选中优）**：在 Redis 维护 `jwt:revoke_before:{userId}`（记录改密/重置时间戳，TTL = `jwt.ttlSeconds`）；`TokenService` / `JwtTokenParser` 校验时比对 `iat < revokeBefore` 即拒绝，零 PG Schema 改动即可实现改密即时踢旧会话。

### 3.3 `ConfigHolder` 调试日志脱敏与配置文件单一真相源（评审 E8、E9）

- **现状定位**：
  - `pomelo-common/src/main/java/com/github/moxib/pomelo/config/ConfigHolder.java:118, 122`
  - 根目录 `conf/config.yaml` 与 `pomelo-common/src/main/resources/conf/config.yaml`
- **问题分析**：
  1. **日志泄露密钥（E8）**：`ConfigHolder.applyEnv` 在 `DEBUG` 级别直接打印 `LOG.debug("Env override: {} = {}", matched, value)`。开启 debug 排障时，`jwt.secret`、`ai.apiKey`、`ai.botPassword`、`livekit.secret`、`mail.password`、`database.password`、`media.secretKey` 会全部明文落盘日志。
  2. **配置双份漂移（E9）**：`pomelo-common/src/main/resources/conf/config.yaml` 仍留存旧版配置（且 `conf/config.yaml` 与之均残留已废弃的 `redis.onlineSetKey: "im:online:users"`），同时 `ClusterHelper` 与 `ConfigHolder` 读取配置路径来源不一致。
- **改进方案**：
  - `ConfigHolder.applyEnv` 打印日志前对命中敏感关键词（`secret`、`password`、`apikey`、`token`、`key`）的路径值脱敏为 `***`。
  - 清理已废弃的 `redis.onlineSetKey` 配置项；明确以根目录 `conf/config.yaml` 为唯一默认配置源（或构建期自动同步），并在 `ClusterHelper` 复用 `ConfigHolder` 加载结果，消除双路径漂移。

---

## 四、方向三：规划中的功能与架构演进

### 4.1 扩容就绪方案对账（`2026-08-20-scale-readiness-plan.md`）

对照当前源码，原规划 6 大项的**真实落地进度**如下（建议同步更新 `docs/TODO.md`）：

| 原规划模块 | 当前真实状态 | 代码证据 | 剩余待办 |
|---|---|---|---|
| **4.1 Snowflake workerId 唯一性** | **已落地** | `LogicMain.java:33-40` 单例共享 `SnowflakeIdGenerator` + `WorkerIdResolver`（Env + Redis 租约） | 仅剩 2.1.1 的时钟回拨防阻塞优化 |
| **4.2 seqsvr 扩容重排** | **已落地** | `MediateManager.java:86-102, 248-327` 已实现重启基准回填与尾部增量 `balance()` | 仅需在大规模扩缩容场景补充阈值/批量窗口调优 |
| **4.3 seqsvr Store 高可用** | **基本落地** | `docker-compose.yml` 已部署 3 副本 `seqsvr-store-1/2/3`；`ReplicatedStoreClient` 已强制校验 `W + R > N` | 剩余：路由表原子落盘（C2）、`force()` 异步化（C6）、禁用多副本下共享地址防误配、冷启动 `loadMaxSeqsData` 分段加载 |
| **4.4 PG 连接池预算** | **未实施** | `conf/config.yaml` 单实例 `maxSize: 64`、`maxWaitQueueSize: 5000` | 多 Logic 实例扩容前需引入 PgBouncer（transaction pooling）或按公式收紧每实例连接池上限 |
| **4.5 Redis 单点** | **部分收敛** | `RedisIdGenerator` 与 `RedisOnlineStatus` 均已移除，爆炸半径缩小 | 仍为单实例 Redis 承载 ClusterManager + 路由 + 黑名单 + 通话态 + AI 状态；高可用需上 Redis Sentinel 并验证 `vertx-redis-clustermanager` failover |
| **4.6 Session 路由/广播兜底** | **已完成架构演进** | 广播兜底已按 `2026-09-18` 设计彻底移除；`ClusterHelper.warnIfNotClustered` 已加 | 若多实例生产部署，可将 `warnIfNotClustered` 升级为可选的 fail-fast 开关 |

---

### 4.2 `seqsvr` 优化方案对账（`2026-09-17-seqsvr-optimization-plan.md`）

原规划第一档（高性价比）中，**第 2 项（Micrometer + Prometheus + Grafana 可观测）已完整上线**，其余三项及第二档高价值项分析如下：

1. **`AllocManager.curSeqs` 空闲驱逐（第一档 #1，强烈建议优先落地）**
   - **现状确认**：`AllocManager.java:102` 为普通 `HashMap<Integer, Long>`，仅在 `curSeq <= baseSectionMaxSeq`（批量刷盘回填后）或号段卸载时才移除；只要某个收件人有过发号且未触发号段边界抬升，条目就会常驻内存。在 `-Xmx512m` 容器下，百万级活跃/历史收件人会导致慢性 OOM。
   - **安全方案**：利用已引入依赖的 `Caffeine`（见根 `pom.xml:136`）替换 `HashMap`，设置合理上限（如 `maximumSize = 200_000`）与 `expireAfterAccess(1h)`。
   - **正确性注意**：驱逐前须确保**不能丢弃大于 `baseSectionMaxSeqs[sectionIdx]` 的值**——即只有当某 section 的 `max_seq` 已经大于等于被驱逐条目的 `curSeq`（或驱逐时仅驱逐未超 `baseSectionMaxSeqs` 的冷条目，或者驱逐前直接抬高对应 section 的 `base` / 仅对 `curSeq <= sectionMaxSeq` 做淘汰，严格保证「重启/驱逐后从 `baseSectionMaxSeqs` 起步绝不回退」）。
   - *修正细节*：直接用无条件 LRU 驱逐 `curSeq > baseSectionMaxSeqs` 的条目会导致该用户的 seq 回退到 `baseSectionMaxSeqs`！正确语义是：**驱逐条目时若 `curSeq > baseSectionMaxSeqs`，必须先将该 section 的 `baseSectionMaxSeqs`（及持久化）提升到 `≥ curSeq`（或直接使用 `sectionMaxSeqs[sectionIdx]` 作为新的起步基准）**，否则不得驱逐。实施前需专门写单测验证驱逐不回退。
2. **Compose Healthcheck 接入（第一档 #3，极低成本）**
   - 当前 `docker-compose.yml` 中大部分服务依赖 `service_started`，可为 `seqsvr-alloc`（`:10105/health`）、`seqsvr-mediate`（`:10106/health`）、`gateway`（`:10104/health`）补充 healthcheck，降低启动期路由风暴。
3. **`SeqClientService.pullRouterFromMediate` 单飞去重（第二档 #7，低成本高价值）**
   - 路由抖动时并发请求会各自向 Mediate 发 `MEDIATE_GET_ROUTER`；缓存一个 `inFlightMediatePull` `Future<Router>` 即可将风暴收敛为单次请求。

---

### 4.3 LLM 流式回复向群聊（C2G）扩展分析

当前 LLM 流式通道（`StreamService`、`AiReplyService`、`pomelo-ai`）仅覆盖 C2C 单聊，向群聊（C2G）延伸的改动面与关键设计决策如下：

1. **触发机制（防全群刷屏）**
   - 复用已落地的群消息 `@` 提及元数据（`im_message_group.ext` 中的 `mentioned_user_ids`）：仅当群消息显式 `@` 了白名单内的 Bot 账号，且 Bot 是该群成员时，才触发流式回复。
2. **协议最小扩展**
   - `stream.proto` 的 `StreamChunk` 新增 `int64 group_id = 13;`（proto3 缺省 0 表示单聊，`> 0` 表示群聊），完全向后兼容 C2C。
   - `C2GService` 在检测到 `@bot` 时，调用 `streamService.prepareGroupStream(groupId, botId)` 预分配 `stream_id`（并在 `C2GNotify.ext["stream_id"]` 下发给 Bot，建议仅对 Bot 的推送信封携带或所有成员忽略）。
3. **分片转推与收尾落库差异**
   - **转推**：`StreamService` 查群成员列表（带短时缓存，避免每片分片都查 PG！），通过 `PushRouter` 扇出推给所有在线群成员；大群（如超过 100 人）可增大合批窗口（如 `batchIntervalMs` 从 150ms 调至 300–500ms）以控制网关下行包量。
   - **收尾**：向 `seqClient.fetchNextSequence(groupId)` 取群序号，写入 `im_message_group`（`id = stream_id`, `client_msg_id = stream_id`），与现有 `GroupPullService` 无缝收敛。
4. **群聊并发与上下文**
   - 单流锁维度从 `userId` 改为 `groupId`（同一群同一时刻最多一条 AI 正在回复，防止多人同时 `@bot` 打爆模型配额）。
   - 对话记忆按 `groupId` 维护（并在上下文 user 消息前附带发言人昵称，区分不同群成员）。

---

### 4.4 音视频通话 Phase 4 演进评估

对照 [2026-09-11-livekit-calling-plan.md](./2026-09-11-livekit-calling-plan.md) 与 [CallService.java](../pomelo-logic-server/src/main/java/com/github/moxib/pomelo/logic/service/CallService.java)，当前 **1:1 与群聊通话 v1（最多 5 人）已落地**，剩余 Phase 4 能力按投入产出排序如下：

| 特性 | 业务价值 | 实现复杂度 | 关键设计要点 |
|---|---|---|---|
| **1. 独立通话记录查询接口** | 高（`im_call` 表与索引已建好） | 极低 | 在 `ApiVerticle` 新增 `GET /api/calls?before=&limit=`（JWT 鉴权），按 `caller_id` / `callee_id` / `participants` 查 `im_call`；注意当前 `participants` 是逗号拼接字符串，若需高效查群通话历史，建议改用 PG `BIGINT[]` + GIN 索引或单独的 `im_call_participant` 关联表 |
| **2. 多设备同振与接听收敛** | 高（多端登录已落地） | 中 | 振铃 `CallEventPush(RINGING)` 目前发往 `userId`（无 `targetPlatform`），网关已自动扇出至所有在线端；需补齐的是：**某一端接听/拒接后，向同一用户的其他端发送 `CANCEL_RINGING` 同步收起振铃弹窗**（可携带 `answeredPlatform` 过滤掉接听端） |
| **3. 群通话语义升级（v2）** | 中 | 中 | 当前 v1 语义为「接通后任一人挂断则整场结束」；升级为「仅最后一人离开或房间空置超时才结束」需微调 `CallService.handleEnd` 与 `answeredSet` 的原子更新（顺带修复评审 A14 的并发写丢失） |
| **4. 屏幕共享** | 中 | 低（后端零改动） | LiveKit SFU 原生支持 `ScreenShare` Track；仅需前端/移动端增加推流与主画面布局，后端 `LiveKitTokenService` 的 `canPublish` 权限已放行 |
| **5. Egress 录制** | 低（重运维） | 高 | 需部署独立的 `livekit-egress` 容器（高 CPU/内存消耗）并对接 MinIO/S3 归档与合规声明，演示/轻量场景不建议过早引入 |

---

## 五、方向四：工程卫生与文档收敛

1. **清理 IDE 残留并补齐 `.gitignore`**
   - 当前 `git status` 显示工作区存在 16 个未跟踪的 Eclipse/OpenIDEA 元数据文件（`.project`、`**/.classpath`、`.openidea/`、`.zcodeignore`），以及 `.idea/compiler.xml` / `.idea/encodings.xml` 变更。
   - 建议在 `.gitignore` 的 `### Eclipse ###` 与 IDE 段落补充 `.project`、`.classpath`、`.openidea/`、`.zcodeignore`，避免后续误提交或干扰评审 diff。
2. **文档与注释与代码对齐**
   - 更新 [docs/TODO.md](./TODO.md)：修正 `2026-08-20-scale-readiness-plan.md` 的完成度描述，标记 2026-12-08 代码评审修复进展。
   - 更新 [AGENTS.md](../AGENTS.md)：引用/转发已实施（移除「未实施」标注）。
   - 清理 [db/schema.sql](../db/schema.sql) 过时注释（如第 18 行 `bcrypt` 实为 `PBKDF2`、第 63 行 `RedisIdGenerator` 已删除、第 130 行群消息 `seq` 已接入）。

---

## 六、推荐落地排期（可执行清单）

### Wave 1：快赢稳定性与安全收口（2026-12-10 已实施）
- [x] `StoreManager.saveCacheRouter` 改为「版本单调校验 + 临时文件 + fsync + 原子替换」（C2）
- [x] `ApiVerticle.passwordResetConfirm` 改为 Redis Lua 原子核销验证码，发信失败释放冷却键（A4、A5）；登录错误提示统一（A2）；请求体上限收紧至 1MB（A13）
- [x] `ConfigHolder.applyEnv` 对敏感配置路径做日志脱敏（E8），清理无用 `redis.onlineSetKey`，补齐 `maven-resources-plugin` 版本号
- [x] `SessionRegistry` 增加 `userId -> platform -> Session` 二级索引（E5）
- [x] `MessageDispatcher`（5s）与 `SeqClientService`（2s）补充显式 EventBus `DeliveryOptions` 超时（E2、C1）；`MessageDispatcher.stop` 注销消费者（E3），网关异常处理判空（E4）
- [x] `.gitignore` 补齐 `.project`、`.classpath`、`.openidea/`、`.zcodeignore`，同步 `db/schema.sql`、`AGENTS.md`、`docs/TODO.md`

### Wave 2：并发解耦与长跑可靠性（2026-12-10 已实施）
- [x] `C2CService` / `StreamService` / `AiReplyService` 引入 `StreamStateStore.tryClaim` 原子归属认领与单次在线快照分流（B2）+ 调换锁/配额顺序并 Lua 原子化（B6）+ 错误兜底不污染记忆（D6）+ 对齐 Bot Markdown 触发与并发/记忆上限（D4、D5）
- [x] `MessageDispatcher` 认证路径改为「验签注册完成后再回 `AUTH_RESP`，验签失败即拒并断连」（E1）
- [x] `StoreVerticle` 将写路径移出主 EventLoop 至单线程有序 Worker（C6）
- [x] `AllocManager.curSeqs` 实现带已持久化水位校验的安全 LRU 驱逐（防百万用户慢性 OOM）+ `updateRouter` 忽略迟到旧版本（C4）
- [x] `SnowflakeIdGenerator` 短时时钟回拨改无阻塞逻辑时钟借位，消除 EventLoop `Thread.sleep` 与自旋等待（B7）

### Wave 3：扩容就绪与高可用（部分已落地，剩余按上线规模排期）
- [x] `MediateManager` 增量 rebalance 算法 + 重启基准状态回填（源码已具备并由 `MediateManagerTest` 覆盖）
- [x] `SeqClientService.pullRouterFromMediate` 单飞去重 + `gateway` / `seqsvr-mediate` / `seqsvr-alloc` `/health` 端点与 Compose healthcheck 接入
- [ ] PG 连接预算治理（PgBouncer / 池上限）与 Redis Sentinel failover 演练

### Wave 4：业务能力迭代（按产品需求排期）
- [ ] 音视频：独立通话记录接口（含 `im_call` 参与方索引优化）、多设备同振收敛、群通话 v2 退出语义、前端屏幕共享
- [ ] AI 助手：LLM 流式回复向群聊（C2G，`@bot` 触发）扩展
