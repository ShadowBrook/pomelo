# Pomelo IM PostgreSQL 热数据 + ScyllaDB 冷数据归档技术设计

- **日期**：2026-12-19
- **状态**：设计草案（待实施）
- **适用模块**：`pomelo-logic-server`、新增可选模块 `pomelo-archive`（或独立归档任务进程）
- **关联文档**：
  - [消息扩散模型与会话键设计](2026-09-08-message-model-and-conversation-key-design.md)
  - [数据库 Schema](../db/schema.sql)

---

## 1. 背景与目标

### 1.1 背景
Pomelo 当前将单聊消息（`im_message_c2c`）与群聊消息（`im_message_group`）全量存于 PostgreSQL：
- `im_message_c2c` 按 `HASH(sender_id)` 分为 4 个分区，利用 `UNIQUE (sender_id, client_msg_id)` 实现单表原子重试幂等。
- 随着在线时间增长与消息量突破千万～亿级，单库全量存储会面临：
  1. B-Tree 索引（`idx_c2c_conversation`、`idx_c2c_recipient_seq`）体积超出内存缓冲池，随机读 IOPS 与 P99 延迟恶化；
  2. 全量备份/恢复、主从重建与 `VACUUM` 耗时线性膨胀；
  3. 高频访问其实高度集中在**最近 3～6 个月**的热消息，更早的冷消息仅在用户向上翻阅历史记录时偶发读取。

### 1.2 为什么选择「PG 热 + ScyllaDB 冷」而非 PG 按月 RANGE 分区
- **保留 PG 强一致单表幂等**：若将 `im_message_c2c` 改为 `PARTITION BY RANGE (created_at)`，PG 要求唯一约束必须包含分区键，必须额外引入 `im_message_c2c_dedup` 去重表或 Redis 弱一致去重。保持 PG 仅存热数据即可继续使用简洁的单表 `ON CONFLICT (sender_id, client_msg_id) DO NOTHING`。
- **为什么是 ScyllaDB**：
  - 兼容 Apache Cassandra CQL 协议与 Java 驱动，但基于 C++ Seastar 引擎（Shard-per-core），**无 JVM GC 停顿**，同硬件下吞吐与内存利用率显著优于 Cassandra。
    - *PoC 实测补充（2026-12-19）*：`io.vertx:vertx-cassandra-client:5.1.5` 实际传递引入的是 `com.datastax.oss:java-driver-core:4.15.0`（非 `org.apache.cassandra:java-driver-core`）；在 Maven 中 `<exclude>com.datastax.oss:java-driver-core</exclude>` 并显式引入 `com.scylladb:java-driver-core:4.18.0.2` 后，与 Vert.x 5.1.5 / Netty 4.2.16.Final 零代码改动兼容（包名保持 `com.datastax.oss.driver.*`）。生产多核节点（`smp > 1`）建议同时开放 shard-aware 端口 `19042`。
  - 天然适合**按会话倒序翻页**（`conversation_id` / `group_id` + `(created_at DESC, id DESC)`）的顺序磁盘扫描。
  - 原生支持 **TWCS（TimeWindowCompactionStrategy）** 压缩策略与列级/行级压缩（Zstd/LZ4），冷数据存储成本低且几乎无写放大。
  - 支持在线水平扩容（加节点即可线性扩展容量），无需停服搬迁。

### 1.3 设计目标与非目标
- **目标**：
  1. PG 仅保留最近 `archive.hotRetentionDays`（默认 **180 天**）热消息，维持稳定体积与低延迟。
  2. 超过保留期的 C2C / C2G 消息按批次异步归档到 ScyllaDB，支持**在线随机向上翻阅任意历史消息**。
  3. **零协议改动**：对 `pomelo-web` / 移动端客户端完全透明，继续复用 `CMD_PULL_REQ` 与 `CMD_GROUP_PULL_MSG_REQ`。
  4. **可开关、可降级**：未启用 `archive.scylla.enabled`（默认 `false`）时零外部依赖，ScyllaDB 抖动时通过 `VertxCircuitBreaker` 快速失败，不影响实时发消息与热数据读写。
- **非目标**：
  - 本文不涉及冷数据的全文模糊搜索（如需全文搜索，另行接入 Elasticsearch / Meilisearch）。
  - 本文不涉及 ScyllaDB 跨洲多活部署（先按单机房 3 节点 `RF=3`、`LOCAL_QUORUM` 设计）。

---

## 2. 总体架构

```mermaid
flowchart LR
    Client["Client (Web)"] --> GW["pomelo-gateway"]
    GW --> Logic["pomelo-logic-server"]

    subgraph WritePath["实时写入与近期读写 (Hot)"]
        Logic -->|"写/幂等/ACK/增量同步/近期翻页"| PG[("PostgreSQL (Primary + Read Replica)\n最近 180 天")]
    end

    subgraph ColdPath["历史翻页穿透 (Cold)"]
        Logic -->|"TieredMessageRepository\n游标跨过热冷水位线"| Scylla[("ScyllaDB Cluster (RF=3)\n> 180 天历史归档")]
    end

    subgraph ArchiveJob["离线归档任务 (Cron / 独立进程)"]
        Worker["MessageArchiver"] -->|"1. 分批只读 SELECT"| PG
        Worker -->|"2. 并发幂等 UPSERT"| Scylla
        Worker -->|"3. 抽样/计数校验"| Scylla
        Worker -->|"4. 小事务 DELETE LIMIT"| PG
    end

    subgraph OSS["对象存储 (MinIO / Silo)"]
        Logic -.->|"读取时实时生成 presigned URL"| OSS
    end
```

### 核心边界：热冷水位线（`archive_watermark_ms`）
在 `im_system_config`（或独立 `im_archive_state` 表）中维护两条水位线：
- `archive.c2c.watermark_ms`：早于该时间戳（Unix 毫秒）的 C2C 消息**已确认归档完成**并可能已从 PG 删除。
- `archive.group.watermark_ms`：早于该时间戳的 C2G 消息**已确认归档完成**并可能已从 PG 删除。

> **关键原则**：**永远用「已归档水位线」而不是 `now() - 180d` 作为删除依据**；只有 `ScyllaDB 写入成功 + 校验通过 + 水位线推进` 之后，才允许从 PG 删除对应时间段的数据，确保**绝不出现“PG 已删、ScyllaDB 未落”的空洞**。

---

## 3. ScyllaDB 数据模型设计（CQL）

### 3.1 Keyspace
生产单机房 3 节点推荐 `NetworkTopologyStrategy` + `replication_factor = 3`：

```cql
CREATE KEYSPACE IF NOT EXISTS pomelo_archive
WITH replication = {
  'class': 'NetworkTopologyStrategy',
  'dc1': 3
}
AND durable_writes = true;
```

### 3.2 为什么必须引入 `bucket`（按月分桶）
在 Cassandra/ScyllaDB 中，若直接把 `PRIMARY KEY (conversation_id, created_at, id)` 作为主键，两个高频聊天的用户（或一个活跃千人群）运行 5 年可能产生数百万条消息，形成 **超宽分区（Large Partition > 100MB）**，导致单节点热点、堆/缓存抖动与压缩缓慢。

引入 **`bucket INT`**（UTC 年月 `YYYYMM`，如 `202612`）作为复合分区键：
- **C2C**：按月分桶（单桶通常仅几 KB～几 MB）。
- **C2G**：按月分桶（若未来出现超活跃万人群，可改为 `YYYYMMDD` 或 10 天桶，需在 `group_buckets` 元数据中记录）。

### 3.3 单聊归档表 `c2c_messages`

```cql
CREATE TABLE IF NOT EXISTS pomelo_archive.c2c_messages (
    conversation_id text,
    bucket          int,
    created_at      bigint,
    id              bigint,
    sender_id       bigint,
    recipient_id    bigint,
    msg_type        smallint,
    content         text,
    seq             bigint,
    status          smallint,
    client_msg_id   bigint,
    PRIMARY KEY ((conversation_id, bucket), created_at, id)
) WITH CLUSTERING ORDER BY (created_at DESC, id DESC)
  AND compaction = {
    'class': 'TimeWindowCompactionStrategy',
    'compaction_window_unit': 'DAYS',
    'compaction_window_size': 30
  }
  AND compression = {
    'sstable_compression': 'ZstdCompressor',
    'chunk_length_in_kb': 16
  }
  AND gc_grace_seconds = 864000;
```

### 3.4 群聊归档表 `group_messages`
注意群聊历史拉取 `PULL_MSG_BACKWARD_SQL` 的游标是 **`seq` 倒序**，因此聚类键直接用 `seq DESC, id DESC`：

```cql
CREATE TABLE IF NOT EXISTS pomelo_archive.group_messages (
    group_id        bigint,
    bucket          int,
    seq             bigint,
    id              bigint,
    sender_id       bigint,
    msg_type        smallint,
    content         text,
    ext             text,
    created_at      bigint,
    client_msg_id   bigint,
    PRIMARY KEY ((group_id, bucket), seq, id)
) WITH CLUSTERING ORDER BY (seq DESC, id DESC)
  AND compaction = {
    'class': 'TimeWindowCompactionStrategy',
    'compaction_window_unit': 'DAYS',
    'compaction_window_size': 30
  }
  AND compression = {
    'sstable_compression': 'ZstdCompressor',
    'chunk_length_in_kb': 16
  }
  AND gc_grace_seconds = 864000;
```

### 3.5 会话分桶索引表（避免翻页空扫）
如果用户两个月前聊过一次、两年前聊过一次，直接从当前 `bucket` 逐月递减查询会扫很多空桶。维护两张极轻量的索引表记录**每个会话实际存在哪些桶**：

```cql
CREATE TABLE IF NOT EXISTS pomelo_archive.c2c_buckets (
    conversation_id text,
    bucket          int,
    PRIMARY KEY (conversation_id, bucket)
) WITH CLUSTERING ORDER BY (bucket DESC);

CREATE TABLE IF NOT EXISTS pomelo_archive.group_buckets (
    group_id        bigint,
    bucket          int,
    PRIMARY KEY (group_id, bucket)
) WITH CLUSTERING ORDER BY (bucket DESC);
```

> 写入归档消息时同步 `INSERT INTO c2c_buckets (conversation_id, bucket) VALUES (?, ?)`（幂等，ScyllaDB 对相同主键自动去重）。单次翻页只需先 `SELECT bucket FROM c2c_buckets WHERE conversation_id = ? AND bucket <= ? LIMIT 6`，即可精准跳过空白月份。

### 3.6 一致性级别与时间限制
- **写入（归档任务）**：`LOCAL_QUORUM`（3 副本至少写成功 2 副本，容忍单节点宕机）。
- **读取（历史翻页）**：`LOCAL_QUORUM`（冷数据只读不改，若追求极致低延迟也可配为 `LOCAL_ONE`）。
- **可选总保留期 TTL**：若业务规定聊天记录最多保留 3 年，可在 `INSERT` 时追加 `USING TTL`（配合 TWCS 过期后整 SSTable 直接删除，零 tombstone）。

---

## 4. 读写路径设计与边界接缝处理

### 4.1 写入路径（不变）
- 实时发消息（`C2CService` / `C2GService` / `StreamService`）**只写 PG**，完全不碰 ScyllaDB，延迟与强一致幂等 100% 保持不变。
- `ACK`（`batchUpdateStatus`）与 `pullPending` / `pullSinceSeq`（近期增量同步）**只读/写 PG**。
  - 超过 180 天的冷消息视为**不可变（Immutable）**，不再接受 `status` 状态回写（用户极少对半年前未读消息点单条已读；归档前可将超期消息统一按原状态归档，或先标记 `status = 2` 避免永远滞留未读数）。

### 4.2 C2C 历史翻页（`pullConversation`）热冷接缝处理
在 `TieredMessageRepository`（装饰器模式，实现现有 `MessageRepository` 接口）中组合 `PgMessageRepository` 与 `ScyllaArchiveRepository`：

```
pullConversation(conversationId, beforeTime, beforeId, limit):
  1. 若 archive 未启用：直接查 PG（readPool）。
  2. 先查 PG（limit 条）：
     - 若 beforeTime > 0 且 beforeTime < watermarkMs - safetyBufferMs（例如 1 小时）：
       直接跳过 PG，从 ScyllaDB 查。
     - 否则查 PG 得到 hotRows。
  3. 若 hotRows.size() == limit：
     - 全部在热库命中，直接返回（99% 请求零 ScyllaDB 开销）。
  4. 若 hotRows.size() < limit（说明可能已翻到热库底部）：
     - remaining = limit - hotRows.size()
     - 若 hotRows 非空：取最后一条（最旧一条）作为冷库新游标 (last.createdAt, last.id)
     - 否则：沿用请求游标 (beforeTime, beforeId)
     - 从 ScyllaDB 按 c2c_buckets 倒序跨桶拉取 remaining 条 coldRows
     - 合并 hotRows + coldRows，按 id 去重（防归档窗口重叠期间的双份数据）
     - 按 (createdAt DESC, id DESC) 排序并截断至 limit 返回
```

**为什么不会漏消息、也不会重复？**
- 归档期间 **先写 ScyllaDB 再删 PG**，重叠窗口内同一条消息可能同时存在于 PG 和 ScyllaDB。
- 合并时按 `id` 去重，且游标严格使用 `(created_at < $1 OR (created_at = $1 AND id < $2))`（对应 CQL 的 tuple 比较 `WHERE (created_at, id) < (?, ?)`），**同毫秒消息也不会丢失**。
- `PullService` 在拿到合并后的 `List<MessageRecord>` 后，**照常调用 `mediaUrlSigner.signContent(...)` 实时生成 OSS/MinIO 预签名链接**（因为归档表里存的是对象 key，不是过期 URL）。

### 4.3 C2G 历史翻页（`pullMessages`）
- `backward == false`（向前增量同步）：**始终走 PG 主库**（不穿冷库）。
- `backward == true`（向上翻阅历史）：在 `TieredGroupRepository` 中复用与 C2C 相同的「PG → 凑不够再穿透 ScyllaDB → 按 `id` 去重 → 按 `seq DESC, id DESC` 截断」逻辑。
- CQL 游标查询：`WHERE group_id = ? AND bucket = ? AND seq < ? LIMIT ?`。

### 4.4 与 Vert.x 5 响应式线程模型的融合
复用项目现有的 `ContextInternal.current().promise()` + `VertxCircuitBreaker` 模式（与 `pomelo-mq` 的 `RocketMqTransport` 一致）：
- ScyllaDB Java Driver（`CqlSession`）内部使用 `CompletionStage<AsyncResultSet>` 全异步 IO。
- `CqlSession` 构建与关闭放在 `vertx.executeBlocking(...)` 中执行。
- 每次查询通过 `session.executeAsync(boundStatement)` 发起，用 `ctx.promise()` 桥接回调用方 EventLoop，外层套 `VertxCircuitBreaker`（`scylla-archive`，如失败率 ≥ 50% 熔断 30s）。
- 熔断或超时时：返回已拿到的 `hotRows`（并设 `hasMore = false` 或透传错误由前端提示“历史归档服务暂不可用”）。

---

## 5. 离线归档任务（Archiver）流程

### 5.1 控制表（PG）

```sql
CREATE TABLE IF NOT EXISTS im_archive_state (
    stream_name   VARCHAR(32) PRIMARY KEY,  -- 'c2c' / 'group'
    watermark_ms  BIGINT      NOT NULL DEFAULT 0,
    last_id       BIGINT      NOT NULL DEFAULT 0,
    archived_rows BIGINT      NOT NULL DEFAULT 0,
    deleted_rows  BIGINT      NOT NULL DEFAULT 0,
    updated_at    TIMESTAMPTZ NOT NULL DEFAULT NOW()
);
```

### 5.2 两阶段归档与安全清理（Copy → Verify → Delete）
建议每天凌晨低峰（如 03:00）由定时任务触发（或独立 `pomelo-archive` worker 按周期运行），**限速执行**，避免抢占在线 IO：

1. **计算目标截止线**：
   - `targetCutoffMs = now() - hotRetentionDays * 86400_000L`（例如 180 天前）。
2. **阶段一：只读拉取 & 幂等写入 ScyllaDB（每批 `batchSize = 1000`）**：
   - 从 PG 只读副本按 `(created_at, id)` 游标读取（命中 `idx_c2c_created_at_brin`）：
     ```sql
     SELECT id, sender_id, recipient_id, conversation_id, msg_type, content,
            seq, status, created_at, client_msg_id
     FROM im_message_c2c
     WHERE (created_at > $1 OR (created_at = $1 AND id > $2))
       AND created_at <= $3
     ORDER BY created_at ASC, id ASC
     LIMIT 1000;
     ```
   - 在客户端计算每条消息的 `bucket = YYYYMM`（UTC）。
   - **禁止**把 1000 条不同 `conversation_id` 塞进同一个 CQL `BATCH`（会压垮协调节点）；改为**限制并发度的异步单条 `executeAsync`**（例如同时 in-flight 64～128 条），同一批次内对 `(conversation_id, bucket)` 去重后再写 `c2c_buckets`。
3. **阶段二：推进水位线**：
   - 本批全部 `LOCAL_QUORUM` 写入成功后，更新 `im_archive_state` 的 `(watermark_ms, last_id, archived_rows)`。
   - 若中途失败，直接中止本次循环；下次从上次持久化的 `(watermark_ms, last_id)` 续传（ScyllaDB 写入天然幂等，重复写安全）。
4. **阶段三：延迟小批量删除 PG 旧数据**：
   - **保留额外缓冲期**（例如 `deleteBufferDays = 7`）：只删除 `created_at <= watermark_ms - 7d` 的数据，给抽样核对与应急回滚留出 7 天窗口。
   - 每次小事务删除 `deleteBatchSize = 2000` 条，每批之间 `sleep(200ms)` 防止主从复制延迟飙升：
     ```sql
     DELETE FROM im_message_c2c
     WHERE ctid IN (
       SELECT ctid FROM im_message_c2c
       WHERE created_at <= $1
       LIMIT 2000
     );
     ```
     > 注意：因为 `im_message_c2c` 是 4 个 HASH 分区表，实际实现中应对 `im_message_c2c_p0`～`p3` 分别执行上述 `ctid` 批删（或带 `PRIMARY KEY (id, sender_id)` 批删），每删完一批立即提交事务释放锁。
   - 配合 PG 表级 `autovacuum_vacuum_scale_factor = 0.05`；若首次大规模清理产生大量空洞，可在维护期使用 `pg_repack` 在线回收磁盘空间。

---

## 6. 媒体文件生命周期联动

- 归档表仅存对象 key（如 `image/1001/202606/xxx.webp`），**不搬迁 MinIO/Silo 中的二进制文件**。
- 如果未来需要降低 OSS 存储成本，建议直接利用对象存储自身的 **Lifecycle Rule**（例如 180 天后自动转低频/归档存储，3 年后与 ScyllaDB TTL 同步过期），无需应用层搬运文件。

---

## 7. 配置与代码模块规划

### 7.1 模块结构
与 `pomelo-llm`、`pomelo-mq` 保持一致，新增共享模块 `pomelo-archive`：
- `ArchiveConfig.java`：读取 `archive.*` 配置。
- `BucketUtil.java`：`epochMs -> YYYYMM`（UTC）转换与桶序列计算。
- `ScyllaSessionManager.java`：管理 `CqlSession` 生命周期（`executeBlocking` 启动/关闭）。
- `ScyllaC2CArchiveStore.java` / `ScyllaGroupArchiveStore.java`：基于 `ContextInternal` + `VertxCircuitBreaker` 的全异步 CQL 读写。
- `pomelo-logic-server` 内新增：
  - `TieredMessageRepository`（装饰 `PgMessageRepository`）
  - `TieredGroupRepository`（装饰 `PgGroupRepository`）
  - `MessageArchiver`（定时归档与批删执行器，支持独立进程模式 `-Dpomelo.role=archiver` 或由单节点 leader 运行）

### 7.2 `conf/config.yaml` 配置示例

```yaml
archive:
  scylla:
    enabled: false
    # 逗号分隔联系点，例如 "scylla-1:9042,scylla-2:9042"
    contactPoints: ""
    localDatacenter: "dc1"
    keyspace: "pomelo_archive"
    username: ""
    password: ""
    requestTimeoutMs: 3000
    readConsistency: "LOCAL_QUORUM"
    writeConsistency: "LOCAL_QUORUM"
  # PG 热数据保留天数
  hotRetentionDays: 180
  # 归档完成后再额外保留 N 天才从 PG 删除（核对与回滚缓冲）
  deleteBufferDays: 7
  # 归档批处理与限速参数
  copyBatchSize: 1000
  copyConcurrency: 64
  deleteBatchSize: 2000
  deleteSleepMs: 200
```

---

## 8. 可观测性与告警指标

通过 `PomeloMetrics` 暴露以下 Prometheus 指标：
- `im.archive.read.total{type="c2c|group", result="ok|fail|circuit_open"}`：冷库穿透查询次数与状态。
- `im.archive.read.latency{type="c2c|group"}`：冷库查询延迟直方图（含跨桶次数）。
- `im.archive.copied.total{type="c2c|group"}`：累计归档写入条数。
- `im.archive.deleted.total{type="c2c|group"}`：累计从 PG 清理条数。
- `im.archive.lag.seconds{type="c2c|group"}`：`(now() - hotRetentionDays) - watermark_ms`，超过 48 小时触发告警。

---

## 9. 分阶段实施路线与风险控制

| 阶段 | 内容 | 验证标准 |
|---|---|---|
| **阶段 1：基础设施与只写归档** | 部署 3 节点 ScyllaDB（`RF=3`），上线 `pomelo-archive` 与 `MessageArchiver`；**只归档不删除、不开启读穿透**（`deleteEnabled=false`、`readEnabled=false`）。 | 跑通全量历史回填；抽样核对 PG 与 ScyllaDB 的行数、内容、顺序、去重一致；PG 主从延迟无明显抖动。 |
| **阶段 2：灰度开启冷读穿透** | 开启 `TieredMessageRepository` / `TieredGroupRepository`，按 `hotRetentionDays` 向下翻页触发冷库读取，继续保留 PG 数据。 | 压测跨水位线翻页无重复、无丢消息、同毫秒排序正确；模拟 ScyllaDB 宕机验证熔断与降级不影响热读写。 |
| **阶段 3：开启延迟批删与长期运行** | 开启 `deleteEnabled=true`（`deleteBufferDays=7`），观察 PG `im_message_c2c` 体积收敛与 `VACUUM` 负载；必要时执行一次 `pg_repack`。 | 连续 2 周 `im.archive.lag.seconds` 稳定、PG 磁盘与 P99 延迟平稳回落。 |

### 主要风险与缓解
1. **归档任务多实例重复执行**：通过 Redis 分布式锁（`SET lock:archive:c2c {nodeId} NX EX 600` + 续期）保证同一时刻只有一个 `MessageArchiver` 实例在跑。
2. **首次全量清理导致 PG 主从延迟**：`deleteBatchSize` 控制在 1000～2000，每批休眠 200ms，并在删除前检查 `pg_stat_replication` 延迟（超阈值自动退避）。
3. **跨月空桶过多**：通过 `c2c_buckets` / `group_buckets` 索引表直接跳桶；单次请求最多跨桶扫描 6 个桶，避免极端长会话单次查询超时。
